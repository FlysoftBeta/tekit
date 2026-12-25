'use strict';

// Host-side hydrate bring-up. The installed App resolves the APK; no push, install, appConfig or
// activation-script overwrite is involved. The run drives the shell-side helper
// app.tekit.adb.HydrateMain, then observes the tekit-daemon process that the helper's hydrate entry
// starts or hands over to. A failed run prints the failed phase, the primary error, the helper
// output and a bounded logcat tail; it writes no files.

const { createAdb, describeResult, deviceCommand, parseDevices, resolveAdb } = require('../installer/adb');
const { DEFAULT_TIMEOUTS } = require('./config');

const APP_PACKAGE = 'app.tekit';
const HYDRATE_CLASS = 'app.tekit.adb.HydrateMain';
const HYDRATE_NICE_NAME = 'tekit-adb';
const DAEMON_NAME = 'tekit-daemon';
const PHASE_NAMES = Object.freeze([
    'device',
    'unlock',
    'package',
    'hydrate',
    'daemon',
    'done',
]);

const POLL_INTERVAL_MS = 1_000;
const QUICK_TIMEOUT_MS = 20_000;
const DUMPSYS_TIMEOUT_MS = 30_000;
const LOGCAT_TIMEOUT_MS = 30_000;
const MAX_DETAIL_CHARS = 4_000;
const LOGCAT_READ_LINES = 4_000;
const LOGCAT_TAIL_LINES = 100;
const LOGCAT_FILTER = /tekit-adb|tekit-daemon|app\.tekit|AndroidRuntime|ActivityManager|PackageManager/;

/** An expected hydrate failure; its message is written for the host operator. */
class HydrateFailure extends Error {
    constructor(message) {
        super(message);
        this.name = 'HydrateFailure';
    }
}

/** The run failed; carries the partial run so the CLI can print the failure report. */
class HydrateError extends Error {
    constructor(message, run) {
        super(message);
        this.name = 'HydrateError';
        this.run = run;
    }
}

function oneLine(text) {
    return String(text).replace(/\s+/g, ' ').trim();
}

function clip(text) {
    const value = String(text);
    return value.length <= MAX_DETAIL_CHARS ? value : `${value.slice(0, MAX_DETAIL_CHARS)}...`;
}

function iso(milliseconds) {
    return new Date(milliseconds).toISOString();
}

/** The `app_process` argv run through `adb shell`; the APK is the installed base APK. */
function hydrateArgs(remoteApk) {
    return [
        `CLASSPATH=${remoteApk}`,
        'app_process',
        '/system/bin',
        `--nice-name=${HYDRATE_NICE_NAME}`,
        HYDRATE_CLASS,
        remoteApk,
    ];
}

function hydrateCommand(remoteApk) {
    return deviceCommand(hydrateArgs(remoteApk));
}

function timeoutOf(config, name) {
    const timeouts = { ...DEFAULT_TIMEOUTS, ...(config.timeouts ?? {}) };
    return timeouts[name];
}

function createRun(options) {
    return {
        startedAt: iso(options.now()),
        config: options.config,
        serial: options.config.serial ?? null,
        rootAdb: null,
        adb: null,
        device: null,
        apkPath: null,
        versionName: null,
        versionCode: null,
        daemonPid: null,
        phases: [],
        active: null,
        hydrateLog: null,
        failedPhase: null,
        error: null,
    };
}

function startPhase(run, name, log) {
    const phase = {
        name,
        startedAt: iso(run.now()),
        finishedAt: null,
        status: 'running',
        detail: null,
    };
    run.phases.push(phase);
    run.active = phase;
    log(`[hydrate] ${name}: start`);
    return phase;
}

function endPhase(run, status, detail, log) {
    const phase = run.active;
    if (phase === null) {
        throw new Error('endPhase called without a running phase');
    }
    phase.finishedAt = iso(run.now());
    phase.status = status;
    phase.detail = detail === null || detail === undefined ? null : clip(detail);
    run.active = null;
    log(`[hydrate] ${phase.name}: ${status}${detail ? ` (${oneLine(detail)})` : ''}`);
}

function markFailure(run, message) {
    const phase = run.active;
    if (phase !== null) {
        phase.finishedAt = iso(run.now());
        phase.status = 'failed';
        phase.detail = clip(message);
        run.failedPhase = phase.name;
        run.active = null;
        return;
    }
    const done = run.phases.find((entry) => entry.name === 'done' && entry.status === 'passed');
    if (done !== undefined) {
        done.finishedAt = iso(run.now());
        done.status = 'failed';
        done.detail = clip(message);
        run.failedPhase = 'done';
        return;
    }
    if (run.phases.length === 0) {
        run.phases.push({
            name: 'device',
            startedAt: run.startedAt,
            finishedAt: iso(run.now()),
            status: 'failed',
            detail: clip(message),
        });
        run.failedPhase = 'device';
        return;
    }
    const last = run.phases[run.phases.length - 1];
    last.finishedAt = iso(run.now());
    last.status = 'failed';
    last.detail = clip(message);
    run.failedPhase = last.name;
}

function skipUnfinished(run) {
    const seen = new Set(run.phases.map((phase) => phase.name));
    for (const name of PHASE_NAMES) {
        if (seen.has(name)) {
            continue;
        }
        run.phases.push({
            name,
            startedAt: null,
            finishedAt: null,
            status: 'skipped',
            detail: 'not reached',
        });
    }
}

function describeDevices(devices) {
    if (devices.length === 0) {
        return '(no devices)';
    }
    return devices.map((device) => `${device.serial} (${device.state})`).join(', ');
}

/** Waits until exactly one online device (or the requested serial) is visible. */
async function waitForDevice(run, options) {
    const timeoutSec = timeoutOf(run.config, 'deviceSec');
    const deadline = options.now() + timeoutSec * 1000;
    for (;;) {
        const listed = run.adb.devices(QUICK_TIMEOUT_MS);
        if (!listed.ok) {
            throw new HydrateFailure(`adb devices -l failed:\n${describeResult(listed)}`);
        }
        const devices = parseDevices(listed.stdout);
        const online = devices.filter((device) => device.state === 'device');
        const requested = run.config.serial ?? null;
        if (requested !== null) {
            const match = devices.find((device) => device.serial === requested);
            if (match !== undefined && match.state === 'device') {
                return match;
            }
            if (options.now() >= deadline) {
                if (match === undefined) {
                    throw new HydrateFailure(
                        `the configured serial ${requested} is not in adb devices. ` +
                        `Devices: ${describeDevices(devices)}`,
                    );
                }
                throw new HydrateFailure(
                    `the configured serial ${requested} is ${match.state}, not online after ` +
                    `${timeoutSec}s; allow USB debugging on the device. ` +
                    `Devices: ${describeDevices(devices)}`,
                );
            }
        } else if (online.length === 1) {
            return online[0];
        } else if (online.length > 1) {
            throw new HydrateFailure(
                `more than one online adb device: ${online.map((device) => device.serial).join(', ')}; ` +
                'set "serial" in the hydrate config',
            );
        } else if (options.now() >= deadline) {
            throw new HydrateFailure(
                `no online adb device after ${timeoutSec}s. Devices: ${describeDevices(devices)}. ` +
                'Connect the device and allow USB debugging.',
            );
        }
        await options.sleep(options.pollIntervalMs);
    }
}

function getprop(run, name) {
    const result = run.adb.getprop(name, QUICK_TIMEOUT_MS);
    if (!result.ok) {
        throw new HydrateFailure(`adb shell getprop ${name} failed:\n${describeResult(result)}`);
    }
    return result.stdout.trim();
}

function readDeviceInfo(run) {
    return {
        serial: run.serial,
        model: getprop(run, 'ro.product.model'),
        release: getprop(run, 'ro.build.version.release'),
        sdkInt: getprop(run, 'ro.build.version.sdk'),
        abi: getprop(run, 'ro.product.cpu.abi'),
    };
}

async function devicePhase(run, options) {
    startPhase(run, 'device', options.log);
    if (options.adb !== undefined && options.adb !== null) {
        run.rootAdb = options.adb;
    } else {
        const adbPath = options.adbPath ?? resolveAdb({
            env: options.env,
            platform: options.platform,
        });
        run.rootAdb = createAdb({
            adbPath,
            env: options.env,
            quickTimeoutMs: options.quickTimeoutMs,
            pushTimeoutMs: options.pushTimeoutMs,
        });
    }
    run.adb = run.rootAdb;
    const selected = await waitForDevice(run, options);
    run.serial = selected.serial;
    run.adb = run.rootAdb.withSerial(selected.serial);
    run.device = readDeviceInfo(run);
    endPhase(
        run,
        'passed',
        `serial=${run.device.serial} model=${run.device.model} ` +
        `build=${run.device.release} sdk=${run.device.sdkInt} abi=${run.device.abi}`,
        options.log,
    );
}

/**
 * Reads why the screen cannot be driven yet, or null when it can. A user without a credential is
 * RUNNING_UNLOCKED right after boot while the lock screen still shows, so both are checked.
 */
function lockedReason(run) {
    const user = run.adb.shell(['dumpsys', 'user'], QUICK_TIMEOUT_MS);
    if (!user.ok) {
        return `dumpsys user failed: ${describeResult(user)}`;
    }
    if (!user.stdout.includes('RUNNING_UNLOCKED')) {
        return `the user is not running unlocked:\n${user.stdout.trim()}`;
    }
    const policy = run.adb.shell(['dumpsys', 'window', 'policy'], QUICK_TIMEOUT_MS);
    if (!policy.ok) {
        return `dumpsys window policy failed: ${describeResult(policy)}`;
    }
    return /\bmIsShowing=true\b/.test(policy.stdout) ? 'the lock screen is showing' : null;
}

async function waitForUnlock(run, options) {
    const timeoutSec = timeoutOf(run.config, 'unlockSec');
    const deadline = options.now() + timeoutSec * 1000;
    for (let asked = false; ; asked = true) {
        const reason = lockedReason(run);
        if (reason === null) {
            return;
        }
        if (options.now() >= deadline) {
            throw new HydrateFailure(
                `the device is still locked after ${timeoutSec}s; hydrate drives the engineering ` +
                `mode. Dismiss the lock screen and rerun.\nLast state: ${reason}`,
            );
        }
        if (!asked) {
            options.log(`waiting up to ${timeoutSec}s: unlock the device and dismiss the lock screen`);
        }
        await options.sleep(options.pollIntervalMs);
    }
}

async function unlockPhase(run, options) {
    startPhase(run, 'unlock', options.log);
    await waitForUnlock(run, options);
    endPhase(run, 'passed', 'the user is unlocked and the lock screen is dismissed', options.log);
}

function firstPackagePath(output) {
    let first = null;
    for (const line of String(output).split(/\r?\n/)) {
        const trimmed = line.trim();
        if (trimmed.startsWith('package:')) {
            const value = trimmed.slice('package:'.length).trim();
            if (value !== '') {
                if (value.endsWith('/base.apk')) {
                    return value;
                }
                if (first === null) {
                    first = value;
                }
            }
        }
    }
    return first;
}

function dumpCodePath(output) {
    const match = /(?:^|\s)codePath=(\S+)/.exec(String(output));
    return match === null ? null : match[1];
}

async function packagePhase(run, options) {
    startPhase(run, 'package', options.log);
    const pathResult = run.adb.shell(['pm', 'path', APP_PACKAGE], QUICK_TIMEOUT_MS);
    let apkPath = pathResult.ok ? firstPackagePath(pathResult.stdout) : null;
    const dumpResult = run.adb.shell(['dumpsys', 'package', APP_PACKAGE], DUMPSYS_TIMEOUT_MS);
    if (apkPath === null && dumpResult.ok) {
        apkPath = dumpCodePath(dumpResult.stdout);
    }
    if (apkPath === null) {
        throw new HydrateFailure(
            `${APP_PACKAGE} is not installed. Hydrate never pushes or installs an APK; run the ` +
            `installer first.\nadb shell pm path output:\n${describeResult(pathResult)}\n` +
            `adb shell dumpsys package output:\n${dumpResult.ok ? dumpResult.stdout.trim() : describeResult(dumpResult)}`,
        );
    }
    run.apkPath = apkPath;
    if (dumpResult.ok) {
        const versionCodeText = /versionCode=(\d+)/.exec(dumpResult.stdout)?.[1];
        const versionName = /versionName=(\S+)/.exec(dumpResult.stdout)?.[1] ?? null;
        const versionCode = Number(versionCodeText);
        run.versionCode = Number.isSafeInteger(versionCode) && versionCode > 0 ? versionCode : null;
        run.versionName = versionName;
    }
    const versionDetail = run.versionCode !== null && run.versionName !== null
        ? `versionName=${run.versionName} versionCode=${run.versionCode}`
        : `installed at ${apkPath}`;
    endPhase(run, 'passed', `${versionDetail}; apk=${apkPath}`, options.log);
}

function helperOutput(result) {
    const stdout = result.stdout.trim();
    const stderr = result.stderr.trim();
    if (stdout !== '' && stderr !== '') {
        return `${stderr}\n${stdout}`;
    }
    return stderr || stdout || '(no output)';
}

function helperLogText(run, result) {
    const exit = result.timedOut
        ? 'timed out'
        : result.error != null
            ? `error (${result.error.message})`
            : result.code;
    return [
        `$ adb -s ${run.serial} shell ${hydrateCommand(run.apkPath)}`,
        `exit: ${exit}`,
        '',
        '--- stdout ---',
        result.stdout.trim() === '' ? '(empty)' : result.stdout.trim(),
        '',
        '--- stderr ---',
        result.stderr.trim() === '' ? '(empty)' : result.stderr.trim(),
        '',
    ].join('\n');
}

async function hydratePhase(run, options) {
    startPhase(run, 'hydrate', options.log);
    await waitForUnlock(run, options);
    const timeoutSec = timeoutOf(run.config, 'hydrateSec');
    const result = run.adb.shell(hydrateArgs(run.apkPath), timeoutSec * 1000);
    run.hydrateLog = helperLogText(run, result);
    if (result.timedOut) {
        throw new HydrateFailure(
            `the hydrate helper did not finish within ${timeoutSec}s; the engineering-mode session ` +
            'may be stuck. The helper output and the logcat tail are printed below.',
        );
    }
    if (!result.ok) {
        throw new HydrateFailure(
            `the hydrate helper failed (exit ${result.code}). Helper output:\n` +
            helperOutput(result),
        );
    }
    endPhase(run, 'passed', 'the helper exited 0', options.log);
}

function findDaemonPid(run) {
    const pidof = run.adb.shell(['pidof', DAEMON_NAME], QUICK_TIMEOUT_MS);
    if (pidof.ok) {
        for (const token of pidof.stdout.trim().split(/\s+/)) {
            const pid = Number(token);
            if (Number.isSafeInteger(pid) && pid > 0) {
                return pid;
            }
        }
    }
    const dump = run.adb.shell(['dumpsys', 'activity', 'processes'], DUMPSYS_TIMEOUT_MS);
    if (!dump.ok) {
        return null;
    }
    const lines = dump.stdout.split(/\r?\n/);
    const nameIndex = lines.findIndex((line) => line.includes(DAEMON_NAME));
    if (nameIndex < 0) {
        return null;
    }
    for (let index = nameIndex; index < Math.min(nameIndex + 4, lines.length); index += 1) {
        const match = /(?:^|\s)pid=(\d+)/.exec(lines[index]) ??
            /(?:^|\s)(\d+):tekit-daemon/.exec(lines[index]);
        if (match === null) {
            continue;
        }
        const pid = Number(match[1]);
        if (Number.isSafeInteger(pid) && pid > 0) {
            return pid;
        }
    }
    return null;
}

async function daemonPhase(run, options) {
    startPhase(run, 'daemon', options.log);
    const timeoutSec = timeoutOf(run.config, 'daemonSec');
    const deadline = options.now() + timeoutSec * 1000;
    for (;;) {
        // An already running daemon is the hand-off target; this phase never stops or replaces it.
        const pid = findDaemonPid(run);
        if (pid !== null) {
            run.daemonPid = pid;
            endPhase(run, 'passed', `${DAEMON_NAME} pid ${pid}`, options.log);
            return;
        }
        if (options.now() >= deadline) {
            break;
        }
        await options.sleep(options.pollIntervalMs);
    }
    throw new HydrateFailure(
        `${DAEMON_NAME} is not running after ${timeoutSec}s. The hydrate entry was submitted but ` +
        'no daemon appeared; check the tekit-daemon and active-instance logcat lines.',
    );
}

function donePhase(run, options) {
    startPhase(run, 'done', options.log);
    endPhase(run, 'passed', 'all phases passed', options.log);
}

async function execute(run, options) {
    await devicePhase(run, options);
    await unlockPhase(run, options);
    await packagePhase(run, options);
    await hydratePhase(run, options);
    await daemonPhase(run, options);
    donePhase(run, options);
}

/**
 * Reads the device log once and keeps the lines that mention a tekit process, the App or a system
 * component that decides installs and activation. The read is bounded by a line count and an adb
 * timeout; the report gets at most LOGCAT_TAIL_LINES lines. A failure is returned, not thrown, so
 * it can never replace the hydrate error that triggered the collection.
 */
function collectLogcat(run) {
    const adb = run.adb ?? run.rootAdb;
    if (adb === null || adb === undefined) {
        return { ok: false, lines: [], total: 0, note: 'adb was not resolved' };
    }
    let result;
    try {
        result = adb.shell(
            ['logcat', '-d', '-v', 'threadtime', '-t', String(LOGCAT_READ_LINES)],
            LOGCAT_TIMEOUT_MS,
        );
    } catch (error) {
        return { ok: false, lines: [], total: 0, note: error.message };
    }
    if (!result.ok) {
        return { ok: false, lines: [], total: 0, note: describeResult(result) };
    }
    const matched = result.stdout
        .split(/\r?\n/)
        .filter((line) => LOGCAT_FILTER.test(line));
    return {
        ok: true,
        lines: matched.slice(-LOGCAT_TAIL_LINES),
        total: matched.length,
        note: null,
    };
}

/** The text printed on failure: phase, primary error, helper output and the logcat tail. */
function formatFailureReport(run) {
    const lines = [`hydrate: failed at ${run.failedPhase ?? 'setup'}`];
    lines.push(String(run.error ?? '').trim());
    if (typeof run.errorStack === 'string') {
        lines.push(clip(run.errorStack).trimEnd());
    }
    if (typeof run.hydrateLog === 'string') {
        lines.push('hydrate: helper output:');
        lines.push(clip(run.hydrateLog).trimEnd());
    }
    const logcat = run.logcat ?? { ok: false, lines: [], total: 0, note: 'not collected' };
    if (logcat.ok) {
        lines.push(
            `hydrate: logcat (last ${logcat.lines.length} of ${logcat.total} matching lines, ` +
            `logcat -d -v threadtime -t ${LOGCAT_READ_LINES}):`,
        );
        if (logcat.lines.length === 0) {
            lines.push('(no matching lines)');
        } else {
            lines.push(...logcat.lines);
        }
    } else {
        lines.push(`hydrate: logcat unavailable: ${oneLine(logcat.note)}`);
    }
    return lines.join('\n');
}

/**
 * Runs the hydrate bring-up. Returns the finished run on success; throws [HydrateError] with the
 * partial run on failure. `options.adb` injects a fake for tests.
 */
async function runHydrate(options) {
    if (options === null || typeof options !== 'object' ||
        options.config === null || typeof options.config !== 'object') {
        throw new Error('runHydrate needs a config object');
    }
    const log = options.log ?? ((line) => console.log(line));
    const now = options.now ?? Date.now;
    const sleep = options.sleep ??
        ((milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds)));
    const context = {
        ...options,
        log,
        now,
        sleep,
        pollIntervalMs: options.pollIntervalMs ?? POLL_INTERVAL_MS,
    };
    const run = createRun(context);
    run.now = now;
    try {
        await execute(run, context);
        return run;
    } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        if (!(error instanceof HydrateFailure) && error instanceof Error && error.stack) {
            run.errorStack = error.stack;
        }
        run.error = message;
        markFailure(run, message);
        skipUnfinished(run);
        run.logcat = collectLogcat(run);
        throw new HydrateError(message, run);
    }
}

module.exports = {
    APP_PACKAGE,
    DAEMON_NAME,
    HYDRATE_CLASS,
    PHASE_NAMES,
    HydrateError,
    HydrateFailure,
    collectLogcat,
    dumpCodePath,
    findDaemonPid,
    firstPackagePath,
    formatFailureReport,
    hydrateArgs,
    hydrateCommand,
    runHydrate,
};
