'use strict';

// Host-side first install for ng. The installer pushes the App APK (and an optional opaque
// appConfig file), runs the shell-side helper app.tekit.adb.BootstrapMain, verifies app.tekit and
// waits for tekit-daemon. It never uses a shell on the host and keeps no deployment state on the
// device. A failed run writes a diagnostics directory under diagnostics/ at the package root.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { createAdb, describeResult, deviceCommand, parseDevices, resolveAdb } = require('./adb');
const { DEFAULT_TIMEOUTS, REPO_ROOT } = require('./config');

const APP_PACKAGE = 'app.tekit';
const MAIN_ACTIVITY = 'app.tekit/.MainActivity';
const BOOTSTRAP_CLASS = 'app.tekit.adb.BootstrapMain';
const BOOTSTRAP_NICE_NAME = 'tekit-adb';
const DAEMON_NAME = 'tekit-daemon';
const REMOTE_APK = '/data/local/tmp/tekit-install.apk';
const REMOTE_APP_CONFIG = '/data/local/tmp/tekit-installer-app-config.json';
// The engineering-mode row channel is the one bootstrap path that must be on /sdcard.
const REMOTE_ROW_STATUS = '/sdcard/tekit/row.status';
const REMOTE_ROW_LOG = '/sdcard/tekit/row.log';
const REMOTE_ROW_CHECK = '/sdcard/tekit/row-check.log';
const ROW_SCENE_FILES = [REMOTE_ROW_STATUS, REMOTE_ROW_LOG, REMOTE_ROW_CHECK];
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
const MAX_DUMPSYS_LINES = 400;
const MAX_LOGCAT_LINES = 500;

const NEXT_STEPS = {
    device: 'Connect exactly one device with USB debugging allowed (or set "serial" in the config) ' +
        'and rerun.',
    unlock: 'Unlock the device and rerun; the engineering-mode UI and the activation need an ' +
        'unlocked user.',
    push: 'Check the USB connection and free space in /data/local/tmp, then rerun.',
    bootstrap: 'Watch the device screen while rerunning: com.sprd.engineermode must open and reach ' +
        'the Adb shell page. Read bootstrap.log, row.status/row.log and the tekit-adb lines in ' +
        'logcat.txt.',
    install: 'The helper exited 0 but app.tekit is not installed. Read package.txt, check the ' +
        'install whitelist and the PackageManager lines in logcat.txt, then rerun.',
    daemon: 'The App is installed but tekit-daemon did not start. Open the App once so it activates ' +
        'the daemon, check that the tekit accessibility service is enabled in logcat.txt, then ' +
        'rerun.',
    done: 'The run reached the end but did not complete; rerun.',
    setup: 'Fix the error above and rerun.',
};

/** An expected installer failure; its message is written for the host operator. */
class InstallerFailure extends Error {
    constructor(message) {
        super(message);
        this.name = 'InstallerFailure';
    }
}

/** The run failed; carries the partial run so callers can print the diagnostics directory. */
class InstallerError extends Error {
    constructor(message, run) {
        super(message);
        this.name = 'InstallerError';
        this.run = run;
        this.outDir = run.outDir;
    }
}

function oneLine(text) {
    return String(text).replace(/\s+/g, ' ').trim();
}

function clip(text) {
    const value = String(text);
    return value.length <= MAX_DETAIL_CHARS ? value : `${value.slice(0, MAX_DETAIL_CHARS)}...`;
}

function timestamp(milliseconds) {
    return new Date(milliseconds).toISOString().replace(/[:.]/g, '-');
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
        finishedAt: null,
        config: options.config,
        outDir: null,
        serial: options.config.serial ?? null,
        rootAdb: null,
        adb: null,
        apk: options.config.apk,
        apkSize: null,
        apkSha256: null,
        device: null,
        versionName: null,
        versionCode: null,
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

async function unlockPhase(run, options) {
    startPhase(run, 'unlock', options.log);
    const timeoutSec = timeoutOf(run.config, 'unlockSec');
    const deadline = options.now() + timeoutSec * 1000;
    let last = '(not read)';
    for (;;) {
        const result = run.adb.shell(['dumpsys', 'user'], QUICK_TIMEOUT_MS);
        if (result.ok && result.stdout.includes('RUNNING_UNLOCKED')) {
            endPhase(run, 'passed', 'the user is running unlocked', options.log);
            return;
        }
        last = result.ok ? result.stdout.trim() : describeResult(result);
        if (options.now() >= deadline) {
            break;
        }
        await options.sleep(options.pollIntervalMs);
    }
    throw new InstallerFailure(
        `the device user is not unlocked after ${timeoutSec}s; the bootstrap and the activation ` +
        `need an unlocked user. Unlock the device and rerun.\nLast dumpsys user:\n${last}`,
    );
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
    const remoteAppConfig = run.appConfigPushed ? REMOTE_APP_CONFIG : null;
    const args = bootstrapArgs(REMOTE_APK, remoteAppConfig);
    const result = run.adb.shell(args, timeoutOf(run.config, 'bootstrapSec') * 1000);
    run.bootstrapLog = bootstrapLogText(run, result);
    if (result.timedOut) {
        throw new InstallerFailure(
            `the bootstrap helper did not finish within ${timeoutOf(run.config, 'bootstrapSec')}s; ` +
            'the engineering-mode session may be stuck. See bootstrap.log.',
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
    const versionDetail = run.versionCode !== null && run.versionName !== null
        ? `versionName=${run.versionName} versionCode=${run.versionCode}`
        : `installed at ${packagePaths[0]}`;
    endPhase(run, 'passed', versionDetail, options.log);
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
        `${DAEMON_NAME} is not running after ${timeoutSec}s. The install likely succeeded but ` +
        'the daemon did not start; check activation and logcat. Open the App once so it activates ' +
        'the daemon, make sure the tekit accessibility service is enabled, then rerun.',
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

function summaryJson(run) {
    return `${JSON.stringify({
        startedAt: run.startedAt,
        finishedAt: run.finishedAt,
        serial: run.serial,
        apk: run.apk,
        apkSize: run.apkSize,
        apkSha256: run.apkSha256,
        appConfig: hasAppConfig(run.config),
        appConfigRemote: hasAppConfig(run.config) ? REMOTE_APP_CONFIG : null,
        device: run.device,
        phases: run.phases.map((phase) => ({
            name: phase.name,
            startedAt: phase.startedAt,
            finishedAt: phase.finishedAt,
            status: phase.status,
            detail: phase.detail,
        })),
        versionName: run.versionName,
        versionCode: run.versionCode,
        daemonPid: run.daemonPid,
        error: run.error,
        errorStack: run.errorStack ?? null,
        diagnosticsDir: run.outDir,
    }, null, 2)}\n`;
}

function ensureDirectory(directory) {
    fs.mkdirSync(directory, { recursive: true });
}

function writeSceneFile(directory, name, content, log) {
    try {
        fs.writeFileSync(path.join(directory, name), content);
    } catch (error) {
        log(`[installer] cannot write ${name}: ${error.message}`);
    }
}

function writeSummary(run, options) {
    try {
        ensureDirectory(run.outDir);
        writeSceneFile(run.outDir, 'summary.json', summaryJson(run), options.log);
    } catch (error) {
        options.log(`[installer] warning: cannot write the summary: ${error.message}`);
    }
}

function probeExec(run, args, timeoutMs) {
    const adb = run.adb ?? run.rootAdb;
    if (adb === null || adb === undefined) {
        return { ok: false, text: 'adb was not resolved' };
    }
    try {
        const result = adb.exec(args, timeoutMs);
        return { ok: result.ok, text: result.ok ? result.stdout.trim() : describeResult(result) };
    } catch (error) {
        return { ok: false, text: error.message };
    }
}

function probeShell(run, args, timeoutMs) {
    const adb = run.adb ?? run.rootAdb;
    if (adb === null || adb === undefined) {
        return { ok: false, text: 'adb was not resolved' };
    }
    try {
        const result = adb.shell(args, timeoutMs);
        return { ok: result.ok, text: result.ok ? result.stdout.trim() : describeResult(result) };
    } catch (error) {
        return { ok: false, text: error.message };
    }
}

function block(title, result) {
    const body = !result.ok
        ? `(failed: ${result.text})`
        : (result.text === '' ? '(empty)' : result.text);
    return `# ${title}\n${body}\n`;
}

function deviceSnapshot(run) {
    const parts = [block('adb devices -l', probeExec(run, ['devices', '-l'], QUICK_TIMEOUT_MS))];
    for (const property of [
        'ro.build.version.release',
        'ro.build.version.sdk',
        'ro.product.model',
        'ro.product.cpu.abi',
    ]) {
        parts.push(block(
            `getprop ${property}`,
            probeShell(run, ['getprop', property], QUICK_TIMEOUT_MS),
        ));
    }
    return parts.join('\n');
}

function packageSnapshot(run) {
    const pmPath = probeShell(run, ['pm', 'path', APP_PACKAGE], QUICK_TIMEOUT_MS);
    const dump = probeShell(run, ['dumpsys', 'package', APP_PACKAGE], DUMPSYS_TIMEOUT_MS);
    let dumpBody;
    if (!dump.ok) {
        dumpBody = `(failed: ${dump.text})`;
    } else {
        const lines = dump.text.split(/\r?\n/);
        dumpBody = lines.length <= MAX_DUMPSYS_LINES
            ? dump.text
            : lines.slice(-MAX_DUMPSYS_LINES).join('\n');
    }
    return `${block(`pm path ${APP_PACKAGE}`, pmPath)}\n` +
        `# dumpsys package ${APP_PACKAGE} (tail ${MAX_DUMPSYS_LINES} lines)\n${dumpBody}\n`;
}

function logcatSnapshot(run) {
    const result = probeShell(
        run,
        [
            'logcat', '-d', '-v', 'threadtime', '-s',
            'tekit-adb:V', 'tekit-daemon:V', 'AndroidRuntime:E',
            'ActivityManager:I', 'PackageManager:I',
        ],
        LOGCAT_TIMEOUT_MS,
    );
    if (!result.ok) {
        return `# logcat\n(failed: ${result.text})\n`;
    }
    const lines = result.text.split(/\r?\n/);
    const tail = lines.length <= MAX_LOGCAT_LINES ? lines : lines.slice(-MAX_LOGCAT_LINES);
    return `# logcat (last ${MAX_LOGCAT_LINES} lines)\n${tail.join('\n')}\n`;
}

/**
 * Pulls one device-side row file into the scene under its own name. A missing file is normal when
 * the helper failed before the page ran; adb reports it and the note is written instead.
 */
function pullRowFile(run, remote, options) {
    const name = path.basename(remote);
    const adb = run.adb ?? run.rootAdb;
    if (adb === null || adb === undefined) {
        writeSceneFile(run.outDir, name, `(adb was not resolved; ${remote} not pulled)\n`, options.log);
        return;
    }
    let result;
    try {
        result = adb.pull(remote, path.join(run.outDir, name), QUICK_TIMEOUT_MS);
    } catch (error) {
        writeSceneFile(run.outDir, name, `(cannot pull ${remote}: ${error.message})\n`, options.log);
        return;
    }
    if (!result.ok) {
        writeSceneFile(
            run.outDir,
            name,
            `(cannot pull ${remote})\n${describeResult(result)}\n`,
            options.log,
        );
    }
}

function rowSnapshot(run, options) {
    ensureDirectory(run.outDir);
    for (const remote of ROW_SCENE_FILES) {
        pullRowFile(run, remote, options);
    }
}

function failureReadme(run, message) {
    const failed = run.failedPhase ?? 'setup';
    return [
        'tekit ng boot installer: the run failed.',
        '',
        `Failed phase: ${failed}`,
        String(message).trim(),
        '',
        'What to try:',
        NEXT_STEPS[failed] ?? NEXT_STEPS.setup,
        '',
        'Files in this directory:',
        '- summary.json: every phase with start/end/status/detail',
        '- device.txt: adb devices -l and the device build properties',
        '- package.txt: pm path / dumpsys package app.tekit',
        '- logcat.txt: tekit-adb, tekit-daemon, AndroidRuntime, ActivityManager and PackageManager',
        '- bootstrap.log: the helper command with its exit status, stdout and stderr',
        '- row.status, row.log, row-check.log: the row channel from /sdcard/tekit',
        '',
    ].join('\n');
}

function writeFailureScene(run, options) {
    try {
        ensureDirectory(run.outDir);
    } catch (error) {
        options.log(`[installer] cannot create ${run.outDir}: ${error.message}`);
        return;
    }
    writeSceneFile(run.outDir, 'summary.json', summaryJson(run), options.log);
    writeSceneFile(run.outDir, 'device.txt', deviceSnapshot(run), options.log);
    writeSceneFile(run.outDir, 'package.txt', packageSnapshot(run), options.log);
    writeSceneFile(run.outDir, 'logcat.txt', logcatSnapshot(run), options.log);
    writeSceneFile(
        run.outDir,
        'bootstrap.log',
        run.bootstrapLog ?? '# the bootstrap phase did not run\n',
        options.log,
    );
    // Row files are not part of cleanupPushed, so they are still on the device here.
    rowSnapshot(run, options);
    writeSceneFile(run.outDir, 'README.txt', failureReadme(run, run.error ?? ''), options.log);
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
    run.outDir = options.outDir ??
        path.join(REPO_ROOT, 'diagnostics', `boot-${timestamp(now())}`);
    try {
        await execute(run, context);
        run.finishedAt = iso(now());
        writeSummary(run, context);
        return run;
    } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        if (!(error instanceof InstallerFailure) && error instanceof Error && error.stack) {
            run.errorStack = error.stack;
        }
        run.error = message;
        markFailure(run, message);
        skipUnfinished(run);
        run.finishedAt = iso(now());
        try {
            writeFailureScene(run, context);
        } catch (sceneError) {
            log(`[installer] cannot write the diagnostics scene: ${sceneError.message}`);
        }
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
    MAIN_ACTIVITY,
    PHASE_NAMES,
    REMOTE_APP_CONFIG,
    REMOTE_APK,
    REMOTE_ROW_CHECK,
    REMOTE_ROW_LOG,
    REMOTE_ROW_STATUS,
    InstallerError,
    InstallerFailure,
    appConfigText,
    bootstrapArgs,
    bootstrapCommand,
    hasAppConfig,
    runInstaller,
};
