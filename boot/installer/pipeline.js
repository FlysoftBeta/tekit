'use strict';

// Host-side first install for tekit. The installer pushes the App APK (and an optional opaque
// appConfig file), runs the shell-side helper app.tekit.adb.BootstrapMain, which prepares the
// Primary in a new or verified tekit work profile. The installer checks the receipt's APK digest
// against the host's staged copy and reports the optional daemon process observation.

const { randomBytes } = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { setImmediate: yieldToEventLoop, setTimeout: delay } = require('node:timers/promises');

const { createAdb, describeResult, deviceCommand, parseDevices, resolveAdb } = require('./adb');
const { DEFAULT_TIMEOUTS } = require('./config');
const { apkSha256, isPrimaryReceiptLine, parsePrimaryReceipt } = require('./primary-receipt');

const APP_PACKAGE = 'app.tekit';
const MAIN_USER_ID = 0;
const SETTINGS_ACTIVITY = 'app.tekit/.SettingsActivity';
const BOOTSTRAP_CLASS = 'app.tekit.adb.BootstrapMain';
const BOOTSTRAP_NICE_NAME = 'tekit-adb';
const DAEMON_NAME = 'tekit-daemon';
const STAGED_APK_NAME = 'tekit.apk';
const PHASE_NAMES = Object.freeze([
    'device',
    'unlock',
    'push',
    'bootstrap',
    'install',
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
// Everything an install or activation failure can plausibly pass through: the two tekit processes,
// the App, the runtime and the two system managers that reject or start packages.
const LOGCAT_FILTER = /tekit-adb|tekit-daemon|app\.tekit|AndroidRuntime|ActivityManager|PackageManager/;

/** An expected installer failure; its message is written for the host operator. */
class InstallerFailure extends Error {
    constructor(message) {
        super(message);
        this.name = 'InstallerFailure';
    }
}

/** The run failed; carries the partial run so the CLI can print the failure report. */
class InstallerError extends Error {
    constructor(message, run) {
        super(message);
        this.name = 'InstallerError';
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

function hasAppConfig(config) {
    return Object.prototype.hasOwnProperty.call(config, 'appConfig');
}

/** The appConfig text as the config loader read it, or its JSON form for a hand-built config. */
function appConfigText(config) {
    if (typeof config.appConfigRaw === 'string') {
        return config.appConfigRaw;
    }
    return JSON.stringify(config.appConfig);
}

/** The `app_process` argv run through `adb shell`; no host shell is involved. */
function bootstrapArgs(remoteApk, remoteAppConfig) {
    const args = [
        `CLASSPATH=${remoteApk}`,
        'app_process',
        '/system/bin',
        `--nice-name=${BOOTSTRAP_NICE_NAME}`,
        BOOTSTRAP_CLASS,
        remoteApk,
    ];
    if (remoteAppConfig !== null) {
        args.push('--app-config', remoteAppConfig);
    }
    return args;
}

function timeoutOf(config, name) {
    const timeouts = { ...DEFAULT_TIMEOUTS, ...(config.timeouts ?? {}) };
    return timeouts[name];
}

function createRun(options) {
    const now = options.now;
    const remotePrefix = `/data/local/tmp/tekit-installer-${randomBytes(16).toString('hex')}`;
    return {
        startedAt: iso(now()),
        config: options.config,
        serial: options.config.serial ?? null,
        rootAdb: null,
        adb: null,
        apk: options.config.apk,
        apkSize: null,
        apkSha256: null,
        device: null,
        versionName: null,
        versionCode: null,
        productVersion: null,
        profileUserId: null,
        daemonAssist: null,
        daemonPid: null,
        phases: [],
        active: null,
        bootstrapLog: null,
        failedPhase: null,
        error: null,
        remoteApk: `${remotePrefix}.apk`,
        remoteAppConfig: hasAppConfig(options.config) ? `${remotePrefix}-app-config.json` : null,
        attemptedPushes: [],
        hostStagingDir: null,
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
    log(`[installer] ${name}: start`);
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
    log(`[installer] ${phase.name}: ${status}${detail ? ` (${oneLine(detail)})` : ''}`);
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

function statFile(file) {
    try {
        return fs.statSync(file);
    } catch (error) {
        return null;
    }
}

function describeDevices(devices) {
    if (devices.length === 0) {
        return '(no devices)';
    }
    return devices.map((device) => `${device.serial} (${device.state})`).join(', ');
}

function selectRequestedDevice(devices, requested) {
    const match = devices.find((device) => device.serial === requested);
    if (match === undefined) {
        return null;
    }
    return match;
}

async function checkInterruption(signal) {
    // SIGINT handlers run once control returns from a synchronous ADB call to the event loop.
    if (signal !== undefined) await yieldToEventLoop(undefined, { signal });
}

/** Waits until exactly one online device (or the requested serial) is visible. */
async function waitForDevice(run, options) {
    const timeoutSec = timeoutOf(run.config, 'deviceSec');
    const deadline = options.now() + timeoutSec * 1000;
    let devices = [];
    for (;;) {
        const listed = run.adb.devices(QUICK_TIMEOUT_MS);
        await checkInterruption(options.signal);
        if (!listed.ok) {
            throw new InstallerFailure(`adb devices -l failed:\n${describeResult(listed)}`);
        }
        devices = parseDevices(listed.stdout);
        const online = devices.filter((device) => device.state === 'device');
        const requested = run.config.serial ?? null;
        if (requested !== null) {
            const match = selectRequestedDevice(devices, requested);
            if (match !== undefined && match !== null && match.state === 'device') {
                return match;
            }
            if (options.now() >= deadline) {
                if (match === undefined || match === null) {
                    throw new InstallerFailure(
                        `the configured serial ${requested} is not in adb devices. ` +
                        `Devices: ${describeDevices(devices)}`,
                    );
                }
                throw new InstallerFailure(
                    `the configured serial ${requested} is ${match.state}, not online after ` +
                    `${timeoutSec}s; allow USB debugging on the device. ` +
                    `Devices: ${describeDevices(devices)}`,
                );
            }
        } else if (online.length === 1) {
            return online[0];
        } else if (online.length > 1) {
            throw new InstallerFailure(
                `more than one online adb device: ${online.map((device) => device.serial).join(', ')}; ` +
                'set "serial" in the installer config',
            );
        } else if (options.now() >= deadline) {
            throw new InstallerFailure(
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
        throw new InstallerFailure(`adb shell getprop ${name} failed:\n${describeResult(result)}`);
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
    await checkInterruption(options.signal);
    const stat = statFile(run.apk);
    if (stat === null || !stat.isFile()) {
        throw new InstallerFailure(
            `APK not found: ${run.apk}\n` +
            'build it first (gradlew.bat :app:assembleDebug), put it at update/tekit.apk in the ' +
            'package, or set "apk" in the installer config',
        );
    }
    try {
        run.hostStagingDir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-'));
        const snapshot = path.join(run.hostStagingDir, STAGED_APK_NAME);
        await fs.promises.copyFile(run.apk, snapshot);
        run.apkSize = (await fs.promises.stat(snapshot)).size;
        run.apkSha256 = await apkSha256(snapshot);
    } catch (error) {
        throw new InstallerFailure(`cannot stage APK ${run.apk}: ${error.message}`);
    }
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
    await checkInterruption(options.signal);
    const selected = await waitForDevice(run, options);
    run.serial = selected.serial;
    run.adb = run.rootAdb.withSerial(selected.serial);
    run.device = readDeviceInfo(run);
    await checkInterruption(options.signal);
    endPhase(
        run,
        'passed',
        `serial=${run.device.serial} model=${run.device.model} ` +
        `build=${run.device.release} sdk=${run.device.sdkInt} abi=${run.device.abi}`,
        options.log,
    );
}

function readUnlockState(run) {
    const user = run.adb.shell(['dumpsys', 'user'], QUICK_TIMEOUT_MS);
    if (!user.ok) {
        return { reason: `dumpsys user failed: ${describeResult(user)}` };
    }
    const startedUsers = /^[ \t]*Started users state: (?:\[([^\]\r\n]*)\]|\{([^}\r\n]*)\})/m.exec(user.stdout);
    const userState = startedUsers === null
        ? /^\s*UserInfo\{0:[^}\r\n]*\}[^\r\n]*\bstate=([A-Z_]+)\b/m.exec(user.stdout)?.[1]
        : /(?:^|,\s*)0=([A-Z_]+|\d+)(?=,|$)/.exec(startedUsers[1] ?? startedUsers[2])?.[1];
    // Android user state dumps can contain the symbolic state or the numeric UserState value.
    if (userState !== 'RUNNING_UNLOCKED' && userState !== '3') {
        return { reason: `Main User ${MAIN_USER_ID} is not running unlocked (${userState ?? 'state unavailable'})` };
    }
    const policy = run.adb.shell(['dumpsys', 'window', 'policy'], QUICK_TIMEOUT_MS);
    if (!policy.ok) {
        return { reason: `dumpsys window policy failed: ${describeResult(policy)}` };
    }
    const monitor = /^[ \t]*mIsShowing=(true|false)[ \t]*\r?$/m.exec(policy.stdout);
    const delegate = /^[ \t]*KeyguardServiceDelegate[ \t]*\r?\n[ \t]+showing=(true|false)[ \t]*\r?$/m.exec(policy.stdout);
    const showing = (monitor ?? delegate)?.[1];
    return showing === 'true'
        ? { reason: 'the lock screen is showing' }
        : { reason: null, keyguardKnown: showing === 'false' };
}

async function waitForUnlock(run, options) {
    const timeoutSec = timeoutOf(run.config, 'unlockSec');
    const deadline = options.now() + timeoutSec * 1000;
    for (let asked = false; ; asked = true) {
        const state = readUnlockState(run);
        await checkInterruption(options.signal);
        if (state.reason === null) {
            return state;
        }
        if (options.now() >= deadline) {
            throw new InstallerFailure(
                `the unlock preflight did not pass within ${timeoutSec}s. Switch to Main User ` +
                `${MAIN_USER_ID}, unlock it and dismiss the lock screen.\nLast state: ${state.reason}`,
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
    const { keyguardKnown } = await waitForUnlock(run, options);
    const keyguard = keyguardKnown ? 'keyguard dismissed' : 'keyguard pending device verification';
    endPhase(run, 'passed', `Main User ${MAIN_USER_ID} is running unlocked; ${keyguard}`, options.log);
}

function writeAppConfigFile(run) {
    const text = appConfigText(run.config);
    if (typeof text !== 'string') {
        throw new InstallerFailure('config.appConfig cannot be serialized as JSON');
    }
    const file = path.join(run.hostStagingDir, 'app-config.json');
    try {
        fs.writeFileSync(file, text, 'utf8');
    } catch (error) {
        throw new InstallerFailure(`cannot write the appConfig temp file ${file}: ${error.message}`);
    }
    return file;
}

async function pushFile(run, local, remote, timeoutMs, signal) {
    await checkInterruption(signal);
    // A failed push can leave a partial file on the device.
    run.attemptedPushes.push(remote);
    const result = run.adb.push(local, remote, timeoutMs);
    await checkInterruption(signal);
    if (!result.ok) {
        throw new InstallerFailure(`adb push to ${remote} failed:\n${describeResult(result)}`);
    }
}

async function pushPhase(run, options) {
    startPhase(run, 'push', options.log);
    const pushTimeoutMs = timeoutOf(run.config, 'pushSec') * 1000;
    options.log(`[installer] pushing ${run.apk} (${run.apkSize} bytes) to ${run.remoteApk}`);
    const snapshot = path.join(run.hostStagingDir, STAGED_APK_NAME);
    await pushFile(run, snapshot, run.remoteApk, pushTimeoutMs, options.signal);
    let detail = `pushed ${run.apkSize} bytes to ${run.remoteApk}`;
    if (run.remoteAppConfig !== null) {
        const file = writeAppConfigFile(run);
        options.log(`[installer] pushing appConfig to ${run.remoteAppConfig}`);
        await pushFile(run, file, run.remoteAppConfig, pushTimeoutMs, options.signal);
        detail += `; appConfig -> ${run.remoteAppConfig}`;
    }
    endPhase(run, 'passed', detail, options.log);
}

function helperOutput(result) {
    const stdout = result.stdout.trim();
    const stderr = result.stderr.trim();
    if (stdout !== '' && stderr !== '') {
        return `${stderr}\n${stdout}`;
    }
    return stderr || stdout || '(no output)';
}

function bootstrapLogText(run, args, result) {
    const exit = result.timedOut
        ? 'timed out'
        : result.error != null
            ? `error (${result.error.message})`
            : result.code;
    return [
        `$ adb -s ${run.serial} shell ${deviceCommand(args)}`,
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

async function bootstrapPhase(run, options) {
    startPhase(run, 'bootstrap', options.log);
    await waitForUnlock(run, options);
    const args = bootstrapArgs(run.remoteApk, run.remoteAppConfig);
    const result = run.adb.shell(args, timeoutOf(run.config, 'bootstrapSec') * 1000);
    run.bootstrapLog = bootstrapLogText(run, args, result);
    await checkInterruption(options.signal);
    const lines = result.stdout.split(/\r*\n/);
    const receipts = lines.filter(isPrimaryReceiptLine);
    const receipt = receipts.length === 1 ? parsePrimaryReceipt(receipts[0]) : null;
    if (result.timedOut && receipt === null) {
        throw new InstallerFailure(
            `the bootstrap helper did not report verified Primary readiness within ` +
            `${timeoutOf(run.config, 'bootstrapSec')}s.`,
        );
    }
    if (!result.ok && !result.timedOut) {
        const reason = result.error == null ? `exit ${result.code}` : result.error.message;
        throw new InstallerFailure(
            `the bootstrap helper failed (${reason}). Helper output:\n` +
            helperOutput(result),
        );
    }
    if (receipt === null) {
        throw new InstallerFailure('the bootstrap helper returned no valid managed Primary readiness result');
    }
    const outcomes = lines.filter((line) => line.startsWith('tekit-adb: daemon-assist '));
    const outcome = outcomes.length === 1 ? /^tekit-adb: daemon-assist (process-observed|failed)$/.exec(outcomes[0]) : null;
    run.daemonAssist = result.timedOut ? 'timed-out' : outcome?.[1] ?? 'unreported';
    for (const line of result.stderr.split(/\r?\n/)) {
        if (/^tekit-adb: Could not release the deployment WakeLock\b/.test(line)) {
            options.log(`[installer] warning: ${oneLine(line)}`);
        }
    }
    endPhase(run, 'passed', 'received the Primary readiness receipt', options.log);
    return receipt;
}

function installPhase(run, options, receipt) {
    startPhase(run, 'install', options.log);
    const { userId, versionCode, versionName, productVersion, sha256 } = receipt;
    if (sha256 !== run.apkSha256) {
        throw new InstallerFailure(
            `the installed APK SHA-256 differs from the local APK. ` +
            `Bootstrap reported ${sha256}. Expected ${run.apkSha256}.`,
        );
    }
    run.profileUserId = userId;
    run.versionCode = versionCode;
    run.versionName = versionName;
    run.productVersion = productVersion;
    endPhase(
        run,
        'passed',
        `productVersion=${productVersion} versionCode=${versionCode}; managed profile user ${userId}`,
        options.log,
    );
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
    await checkInterruption(options.signal);
    if (run.daemonAssist !== 'process-observed') {
        endPhase(run, 'warning', `daemon assistance ${run.daemonAssist}; session unverified`, options.log);
        return;
    }
    const timeoutSec = timeoutOf(run.config, 'daemonSec');
    const deadline = options.now() + timeoutSec * 1000;
    for (;;) {
        let pid;
        try {
            pid = findDaemonPid(run);
        } catch (error) {
            run.daemonAssist = 'process-unobserved';
            endPhase(run, 'warning', `daemon process check failed: ${error.message}`, options.log);
            return;
        }
        await checkInterruption(options.signal);
        if (pid !== null) {
            run.daemonPid = pid;
            endPhase(run, 'passed', `${DAEMON_NAME} pid ${pid} observed by name; session unverified`, options.log);
            return;
        }
        if (options.now() >= deadline) {
            break;
        }
        await options.sleep(options.pollIntervalMs);
    }
    run.daemonAssist = 'process-unobserved';
    endPhase(
        run,
        'warning',
        `${DAEMON_NAME} process not observed within ${timeoutSec}s; session unverified`,
        options.log,
    );
}

function donePhase(run, options) {
    startPhase(run, 'done', options.log);
    endPhase(run, 'passed', 'verified managed Primary deployment', options.log);
}

function cleanupDeviceStaging(run, options) {
    for (const remote of run.attemptedPushes) {
        const result = run.adb.shell(['rm', '-f', remote], QUICK_TIMEOUT_MS);
        if (!result.ok) {
            options.log(`[installer] warning: could not remove ${remote}`);
        }
    }
}

async function execute(run, options) {
    await devicePhase(run, options);
    await unlockPhase(run, options);
    let receipt;
    try {
        await pushPhase(run, options);
        receipt = await bootstrapPhase(run, options);
    } finally {
        cleanupDeviceStaging(run, options);
    }
    installPhase(run, options, receipt);
    await daemonPhase(run, options);
    donePhase(run, options);
}

/**
 * Reads the device log once and keeps the lines that mention a tekit process, the App or a system
 * component that decides installs and activation. The read is bounded by a line count and an adb
 * timeout; the report gets at most LOGCAT_TAIL_LINES lines. A failure is returned, not thrown, so
 * it can never replace the installer error that triggered the collection.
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
    const outcome = run.interrupted ? 'interrupted' : 'failed';
    const lines = [`installer: ${outcome} at ${run.failedPhase ?? 'setup'}`];
    if (!run.interrupted) lines.push(String(run.error ?? '').trim());
    if (typeof run.errorStack === 'string') {
        lines.push(clip(run.errorStack).trimEnd());
    }
    if (typeof run.bootstrapLog === 'string') {
        lines.push('installer: helper output:');
        lines.push(clip(run.bootstrapLog).trimEnd());
    }
    if (run.interrupted) return lines.join('\n');
    const logcat = run.logcat ?? { ok: false, lines: [], total: 0, note: 'not collected' };
    if (logcat.ok) {
        lines.push(
            `installer: logcat (last ${logcat.lines.length} of ${logcat.total} matching lines, ` +
            `logcat -d -v threadtime -t ${LOGCAT_READ_LINES}):`,
        );
        if (logcat.lines.length === 0) {
            lines.push('(no matching lines)');
        } else {
            lines.push(...logcat.lines);
        }
    } else {
        lines.push(`installer: logcat unavailable: ${oneLine(logcat.note)}`);
    }
    return lines.join('\n');
}

/**
 * Runs the installer. Returns the finished run on success; throws [InstallerError] with the
 * partial run on failure. `options.signal` stops between synchronous ADB calls.
 * `options.adb` injects a fake for tests.
 */
async function runInstaller(options) {
    if (options === null || typeof options !== 'object' ||
        options.config === null || typeof options.config !== 'object') {
        throw new Error('runInstaller needs a config object');
    }
    const log = options.log ?? ((line) => console.log(line));
    const now = options.now ?? Date.now;
    const sleep = options.sleep ?? ((milliseconds) => delay(milliseconds, undefined, { signal: options.signal }));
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
        run.interrupted = options.signal?.aborted === true && error?.code === 'ABORT_ERR';
        const detail = error instanceof Error ? error.message : String(error);
        const message = run.interrupted ? 'installation interrupted' : detail;
        if (!run.interrupted && !(error instanceof InstallerFailure) && error instanceof Error && error.stack) {
            run.errorStack = error.stack;
        }
        run.error = message;
        markFailure(run, message);
        skipUnfinished(run);
        if (!run.interrupted) run.logcat = collectLogcat(run);
        throw new InstallerError(message, run);
    } finally {
        if (run.hostStagingDir !== null) {
            try {
                fs.rmSync(run.hostStagingDir, { recursive: true, force: true });
            } catch (error) {
                log(`[installer] warning: cannot remove ${run.hostStagingDir}`);
            }
            run.hostStagingDir = null;
        }
    }
}

module.exports = {
    APP_PACKAGE,
    BOOTSTRAP_CLASS,
    DAEMON_NAME,
    PHASE_NAMES,
    SETTINGS_ACTIVITY,
    InstallerError,
    InstallerFailure,
    appConfigText,
    collectLogcat,
    formatFailureReport,
    hasAppConfig,
    runInstaller,
};
