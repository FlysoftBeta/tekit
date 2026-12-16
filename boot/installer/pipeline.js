'use strict';

// Host-side first install for tekit. The installer pushes the App APK (and an optional opaque
// appConfig file), runs the shell-side helper app.tekit.adb.BootstrapMain, which prepares the
// managed profile and starts the managed Primary, verifies app.tekit in the main user and the
// managed profile and waits for tekit-daemon. It never uses a shell on the host and keeps no
// deployment state on the device. A failed run prints the failed phase, the primary error, the
// helper output and a bounded logcat tail; it writes no files.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { createAdb, describeResult, deviceCommand, parseDevices, resolveAdb } = require('./adb');
const { DEFAULT_TIMEOUTS } = require('./config');

const APP_PACKAGE = 'app.tekit';
const MANAGED_PROFILE_USER_KEY = 'tekit_managed_profile_user';
const SETTINGS_ACTIVITY = 'app.tekit/.SettingsActivity';
const BOOTSTRAP_CLASS = 'app.tekit.adb.BootstrapMain';
const BOOTSTRAP_NICE_NAME = 'tekit-adb';
const DAEMON_NAME = 'tekit-daemon';
const REMOTE_APK = '/data/local/tmp/tekit-install.apk';
const REMOTE_APP_CONFIG = '/data/local/tmp/tekit-installer-app-config.json';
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
function bootstrapArgs(remoteApk = REMOTE_APK, remoteAppConfig = null) {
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

function bootstrapCommand(remoteAppConfig = null) {
    return deviceCommand(bootstrapArgs(REMOTE_APK, remoteAppConfig));
}

function timeoutOf(config, name) {
    const timeouts = { ...DEFAULT_TIMEOUTS, ...(config.timeouts ?? {}) };
    return timeouts[name];
}

function createRun(options) {
    const now = options.now;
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
        profileUserId: null,
        daemonPid: null,
        phases: [],
        active: null,
        bootstrapLog: null,
        failedPhase: null,
        error: null,
        apkPushed: false,
        appConfigPushed: false,
        appConfigTempDir: null,
        appConfigFile: null,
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

function sha256File(file) {
    return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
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

/** Waits until exactly one online device (or the requested serial) is visible. */
async function waitForDevice(run, options) {
    const timeoutSec = timeoutOf(run.config, 'deviceSec');
    const deadline = options.now() + timeoutSec * 1000;
    let devices = [];
    for (;;) {
        const listed = run.adb.devices(QUICK_TIMEOUT_MS);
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
    const stat = statFile(run.apk);
    if (stat === null || !stat.isFile()) {
        throw new InstallerFailure(
            `APK not found: ${run.apk}\n` +
            'build it first (gradlew.bat :app:assembleDebug), put it at update/tekit.apk in the ' +
            'package, or set "apk" in the installer config',
        );
    }
    run.apkSize = stat.size;
    run.apkSha256 = sha256File(run.apk);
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
 * RUNNING_UNLOCKED right after boot while the lock screen still shows, so both are checked. A build
 * whose window policy dump has no keyguard state is judged by the user state alone.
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
            throw new InstallerFailure(
                `the device is still locked after ${timeoutSec}s; the bootstrap and the activation ` +
                `drive the screen. Dismiss the lock screen and rerun.\nLast state: ${reason}`,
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

function writeAppConfigFile(config) {
    const text = appConfigText(config);
    if (typeof text !== 'string') {
        throw new InstallerFailure('config.appConfig cannot be serialized as JSON');
    }
    let directory;
    try {
        directory = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-'));
    } catch (error) {
        throw new InstallerFailure(
            `cannot create a temporary directory for appConfig: ${error.message}`,
        );
    }
    const file = path.join(directory, 'app-config.json');
    try {
        fs.writeFileSync(file, text, 'utf8');
    } catch (error) {
        throw new InstallerFailure(`cannot write the appConfig temp file ${file}: ${error.message}`);
    }
    return { directory, file };
}

async function pushPhase(run, options) {
    startPhase(run, 'push', options.log);
    const pushTimeoutMs = timeoutOf(run.config, 'pushSec') * 1000;
    options.log(`[installer] pushing ${run.apk} (${run.apkSize} bytes) to ${REMOTE_APK}`);
    const apkPush = run.adb.push(run.apk, REMOTE_APK, pushTimeoutMs);
    if (!apkPush.ok) {
        throw new InstallerFailure(`adb push to ${REMOTE_APK} failed:\n${describeResult(apkPush)}`);
    }
    run.apkPushed = true;
    let detail = `pushed ${run.apkSize} bytes to ${REMOTE_APK}`;
    if (hasAppConfig(run.config)) {
        const written = writeAppConfigFile(run.config);
        run.appConfigTempDir = written.directory;
        run.appConfigFile = written.file;
        options.log(`[installer] pushing appConfig to ${REMOTE_APP_CONFIG}`);
        const configPush = run.adb.push(written.file, REMOTE_APP_CONFIG, pushTimeoutMs);
        if (!configPush.ok) {
            throw new InstallerFailure(
                `adb push to ${REMOTE_APP_CONFIG} failed:\n${describeResult(configPush)}`,
            );
        }
        run.appConfigPushed = true;
        detail += `; appConfig -> ${REMOTE_APP_CONFIG}`;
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

function bootstrapLogText(run, result) {
    const exit = result.timedOut
        ? 'timed out'
        : result.error != null
            ? `error (${result.error.message})`
            : result.code;
    return [
        `$ adb -s ${run.serial} shell ${bootstrapCommand(run.appConfigPushed ? REMOTE_APP_CONFIG : null)}`,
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
    const remoteAppConfig = run.appConfigPushed ? REMOTE_APP_CONFIG : null;
    const args = bootstrapArgs(REMOTE_APK, remoteAppConfig);
    const result = run.adb.shell(args, timeoutOf(run.config, 'bootstrapSec') * 1000);
    run.bootstrapLog = bootstrapLogText(run, result);
    if (result.timedOut) {
        throw new InstallerFailure(
            `the bootstrap helper did not finish within ${timeoutOf(run.config, 'bootstrapSec')}s; ` +
            'the engineering-mode session may be stuck. The helper output and the logcat tail are ' +
            'printed below.',
        );
    }
    if (!result.ok) {
        throw new InstallerFailure(
            `the bootstrap helper failed (exit ${result.code}). Helper output:\n` +
            helperOutput(result),
        );
    }
    endPhase(run, 'passed', 'the helper exited 0', options.log);
}

/**
 * Reads the managed profile user id the device helper writes to Settings.Global, or throws when the
 * marker is absent, malformed or unreadable. A missing marker means the helper did not complete the
 * profile setup.
 */
function readProfileUserId(run) {
    const result = run.adb.shell(
        ['settings', 'get', 'global', MANAGED_PROFILE_USER_KEY],
        QUICK_TIMEOUT_MS,
    );
    if (!result.ok) {
        throw new InstallerFailure(
            `reading the bootstrap marker ${MANAGED_PROFILE_USER_KEY} failed:\n` +
            describeResult(result),
        );
    }
    const text = result.stdout.trim();
    const profileUserId = Number(text);
    if (!/^[1-9]\d*$/.test(text) ||
        !Number.isSafeInteger(profileUserId) || profileUserId <= 0) {
        const shown = text === '' ? 'empty' : JSON.stringify(text);
        throw new InstallerFailure(
            `the bootstrap marker ${MANAGED_PROFILE_USER_KEY} was not written or is invalid ` +
            `(${shown}); the helper did not write the managed profile user. Check the bootstrap ` +
            `log, then rerun.\nadb shell settings get global ${MANAGED_PROFILE_USER_KEY}:\n` +
            describeResult(result),
        );
    }
    return profileUserId;
}

function profileUserIdText(run) {
    return String(run.profileUserId);
}

/** The managed profile must hold the same App package the main user has. */
function verifyManagedPackage(run) {
    const user = profileUserIdText(run);
    const result = run.adb.shell(
        ['pm', 'list', 'packages', '--user', user, APP_PACKAGE],
        QUICK_TIMEOUT_MS,
    );
    const installed = result.stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .includes(`package:${APP_PACKAGE}`);
    if (!result.ok || !installed) {
        throw new InstallerFailure(
            `${APP_PACKAGE} is not installed for managed profile user ${user} after the ` +
            `bootstrap. adb shell pm list packages --user ${user} ${APP_PACKAGE} output:\n` +
            describeResult(result),
        );
    }
}

async function installPhase(run, options) {
    startPhase(run, 'install', options.log);
    const pathResult = run.adb.shell(['pm', 'path', APP_PACKAGE], QUICK_TIMEOUT_MS);
    const packagePaths = pathResult.stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter((line) => line.startsWith('package:'));
    if (!pathResult.ok || packagePaths.length === 0) {
        throw new InstallerFailure(
            `${APP_PACKAGE} is not installed after the bootstrap. adb shell pm path output:\n` +
            describeResult(pathResult),
        );
    }
    const dumpResult = run.adb.shell(['dumpsys', 'package', APP_PACKAGE], DUMPSYS_TIMEOUT_MS);
    if (!dumpResult.ok) {
        throw new InstallerFailure(
            `adb shell dumpsys package ${APP_PACKAGE} failed:\n${describeResult(dumpResult)}`,
        );
    }
    const versionCodeText = /versionCode=(\d+)/.exec(dumpResult.stdout)?.[1];
    const versionName = /versionName=(\S+)/.exec(dumpResult.stdout)?.[1] ?? null;
    const versionCode = Number(versionCodeText);
    run.versionCode = Number.isSafeInteger(versionCode) && versionCode > 0 ? versionCode : null;
    run.versionName = versionName;
    run.profileUserId = readProfileUserId(run);
    verifyManagedPackage(run);
    const versionDetail = run.versionCode !== null && run.versionName !== null
        ? `versionName=${run.versionName} versionCode=${run.versionCode}`
        : `installed at ${packagePaths[0]}`;
    endPhase(
        run,
        'passed',
        `${versionDetail}; managed profile user ${run.profileUserId}`,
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
    const timeoutSec = timeoutOf(run.config, 'daemonSec');
    const deadline = options.now() + timeoutSec * 1000;
    for (;;) {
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
    throw new InstallerFailure(
        `${DAEMON_NAME} is not running after ${timeoutSec}s. The bootstrap helper starts the ` +
        'daemon through EngineerMode with target=managed; the install likely succeeded but the ' +
        'daemon did not start. Check the bootstrap log, the tekit_managed_profile_user profile ' +
        'marker and logcat, then rerun.',
    );
}

function donePhase(run, options) {
    startPhase(run, 'done', options.log);
    endPhase(run, 'passed', 'all phases passed', options.log);
}

function cleanupPushed(run, options) {
    const adb = run.adb ?? run.rootAdb;
    if (adb !== null && adb !== undefined) {
        if (run.apkPushed) {
            const result = adb.shell(['rm', '-f', REMOTE_APK], QUICK_TIMEOUT_MS);
            if (!result.ok) {
                options.log(`[installer] warning: could not remove ${REMOTE_APK}`);
            }
        }
        if (run.appConfigPushed) {
            const result = adb.shell(['rm', '-f', REMOTE_APP_CONFIG], QUICK_TIMEOUT_MS);
            if (!result.ok) {
                options.log(`[installer] warning: could not remove ${REMOTE_APP_CONFIG}`);
            }
        }
    }
    run.apkPushed = false;
    run.appConfigPushed = false;
    if (run.appConfigTempDir !== null) {
        try {
            fs.rmSync(run.appConfigTempDir, { recursive: true, force: true });
        } catch (error) {
            options.log(`[installer] warning: cannot remove ${run.appConfigTempDir}`);
        }
        run.appConfigTempDir = null;
        run.appConfigFile = null;
    }
}

async function execute(run, options) {
    await devicePhase(run, options);
    await unlockPhase(run, options);
    await pushPhase(run, options);
    try {
        await bootstrapPhase(run, options);
    } finally {
        cleanupPushed(run, options);
    }
    await installPhase(run, options);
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
    const lines = [`installer: failed at ${run.failedPhase ?? 'setup'}`];
    lines.push(String(run.error ?? '').trim());
    if (typeof run.errorStack === 'string') {
        lines.push(clip(run.errorStack).trimEnd());
    }
    if (typeof run.bootstrapLog === 'string') {
        lines.push('installer: helper output:');
        lines.push(clip(run.bootstrapLog).trimEnd());
    }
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
 * partial run on failure. `options.adb` injects a fake for tests.
 */
async function runInstaller(options) {
    if (options === null || typeof options !== 'object' ||
        options.config === null || typeof options.config !== 'object') {
        throw new Error('runInstaller needs a config object');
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
        if (!(error instanceof InstallerFailure) && error instanceof Error && error.stack) {
            run.errorStack = error.stack;
        }
        run.error = message;
        markFailure(run, message);
        skipUnfinished(run);
        run.logcat = collectLogcat(run);
        throw new InstallerError(message, run);
    } finally {
        cleanupPushed(run, context);
        if (run.appConfigTempDir !== null) {
            try {
                fs.rmSync(run.appConfigTempDir, { recursive: true, force: true });
            } catch (error) {
                log(`[installer] warning: cannot remove ${run.appConfigTempDir}`);
            }
            run.appConfigTempDir = null;
        }
    }
}

module.exports = {
    APP_PACKAGE,
    BOOTSTRAP_CLASS,
    DAEMON_NAME,
    MANAGED_PROFILE_USER_KEY,
    PHASE_NAMES,
    SETTINGS_ACTIVITY,
    REMOTE_APP_CONFIG,
    REMOTE_APK,
    InstallerError,
    InstallerFailure,
    appConfigText,
    bootstrapArgs,
    bootstrapCommand,
    collectLogcat,
    formatFailureReport,
    hasAppConfig,
    runInstaller,
};
