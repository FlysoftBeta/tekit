#!/usr/bin/env node
'use strict';

// Host-side boot installer for ng. It pushes the App APK to /data/local/tmp/tekit-bootstrap.apk,
// runs the shell-side helper (app.tekit.adb.BootstrapMain, uid 2000), verifies the installed
// package and waits for the App to activate tekit-daemon. Every phase is recorded in summary.json;
// a failed run writes a device scene next to it. It never uploads, never uses root and keeps no
// deployment state on the device.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const ngRoot = path.join(__dirname, '..', '..');
const repoRoot = path.join(ngRoot, '..');
const releaseApk = path.join(repoRoot, 'develop', 'release', 'out', 'ng', 'tekit.apk');
const debugApk = path.join(ngRoot, 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk');

const remoteApk = '/data/local/tmp/tekit-bootstrap.apk';
// Mirrors app.tekit.protocol.Endpoints.
const appPackage = 'app.tekit';
const daemonName = 'tekit-daemon';
const bootstrapClass = 'app.tekit.adb.BootstrapMain';

const DEFAULT_TIMEOUT_SEC = 120;
const POLL_INTERVAL_MS = 1_000;
const ADB_QUICK_TIMEOUT_MS = 20_000;
const ADB_PUSH_TIMEOUT_MS = 120_000;
const ADB_BOOTSTRAP_TIMEOUT_MS = 180_000;
const ADB_DUMPSYS_TIMEOUT_MS = 30_000;
const ADB_LOGCAT_TIMEOUT_MS = 30_000;
const DIAGNOSTICS_TIMEOUT_MS = 20_000;
const MAX_DETAIL_CHARS = 4_000;
const MAX_DUMPSYS_LINES = 400;
const MAX_LOGCAT_LINES = 500;
const PHASE_NAMES = ['device', 'unlock', 'push', 'bootstrap', 'install', 'daemon', 'done'];

const USAGE = `Usage: node tools/boot/install.js [options]

Pushes the ng App APK over adb, runs the shell-side bootstrap helper
(app.tekit.adb.BootstrapMain), verifies the installed app.tekit and waits for the App to start
tekit-daemon. It never uploads, never uses root and keeps no state on the device.

Options:
  --apk <path>        APK to install. Default: ../develop/release/out/ng/tekit.apk when present,
                      otherwise app/build/outputs/apk/debug/app-debug.apk (resolved from ng/).
  --serial <serial>   Target device; required when more than one device is online.
  --out <dir>         Diagnostics directory. Default: ../develop/tmp/ng/boot-<timestamp>.
  --timeout <sec>     Seconds to wait for an unlocked user and for tekit-daemon (default: 120).
  --help, -h          Show this help and exit.

Exit status: 0 only when every phase passes, 1 otherwise. On failure the last line printed is the
diagnostics directory.`;

const NEXT_STEPS = {
    device: 'Connect exactly one device with USB debugging allowed (or pass --serial when several ' +
        'are online) and rerun.',
    unlock: 'Unlock the device and rerun; the engineering-mode UI and the activation need an ' +
        'unlocked user.',
    push: 'Check the USB connection and free space in /data/local/tmp, then rerun.',
    bootstrap: 'Watch the device screen while rerunning: com.sprd.engineermode must open and reach ' +
        'the Adb shell page. Read bootstrap.log and the tekit-adb lines in logcat.txt.',
    install: 'The helper exited 0 but app.tekit is not installed or has no readable version. Read ' +
        'package.txt, the install whitelist in settings.txt and the PackageManager/ActivityManager ' +
        'lines in logcat.txt, then rerun.',
    daemon: 'The App is installed but tekit-daemon did not start. Open the App once so it activates ' +
        'the daemon, check that the tekit accessibility service is enabled in settings.txt, read ' +
        'the tekit-daemon lines in logcat.txt, then rerun.',
    done: 'The run reached the end but did not complete; rerun.',
    setup: 'Fix the error above and rerun.',
};

class UsageError extends Error {}

class BootError extends Error {}

function fail(message) {
    throw new BootError(message);
}

function nowIso() {
    return new Date().toISOString();
}

function timestamp() {
    return nowIso().replace(/[:.]/g, '-');
}

function clip(text) {
    const value = String(text);
    return value.length <= MAX_DETAIL_CHARS ? value : `${value.slice(0, MAX_DETAIL_CHARS)}...`;
}

function oneLine(text) {
    return String(text).replace(/\s+/g, ' ').trim();
}

function sleep(ms) {
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
}

function sha256File(file) {
    return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}

function parseArgs(argv) {
    const options = {
        apk: null,
        serial: null,
        out: null,
        timeoutSec: DEFAULT_TIMEOUT_SEC,
        help: false,
    };
    for (let index = 0; index < argv.length; index += 1) {
        const arg = argv[index];
        const separator = arg.indexOf('=');
        const name = separator >= 0 ? arg.slice(0, separator) : arg;
        const inlineValue = separator >= 0 ? arg.slice(separator + 1) : null;
        const value = () => {
            if (inlineValue !== null) {
                return inlineValue;
            }
            index += 1;
            if (index >= argv.length) {
                throw new UsageError(`${name} needs a value`);
            }
            return argv[index];
        };
        switch (name) {
            case '--help':
            case '-h':
                options.help = true;
                break;
            case '--apk':
                options.apk = value();
                break;
            case '--serial':
                options.serial = value();
                break;
            case '--out':
                options.out = value();
                break;
            case '--timeout': {
                const text = value();
                const seconds = Number(text);
                if (!Number.isInteger(seconds) || seconds <= 0) {
                    throw new UsageError('--timeout needs a positive number of seconds');
                }
                options.timeoutSec = seconds;
                break;
            }
            default:
                throw new UsageError(`unknown option: ${arg}`);
        }
    }
    if (options.serial !== null && options.serial.trim() === '') {
        throw new UsageError('--serial needs a non-empty serial');
    }
    if (options.apk !== null && options.apk.trim() === '') {
        throw new UsageError('--apk needs a non-empty path');
    }
    if (options.out !== null && options.out.trim() === '') {
        throw new UsageError('--out needs a non-empty path');
    }
    return {
        help: options.help,
        apk: options.apk === null
            ? (fs.existsSync(releaseApk) ? releaseApk : debugApk)
            : path.resolve(process.cwd(), options.apk),
        serial: options.serial,
        outDir: options.out === null
            ? path.join(repoRoot, 'develop', 'tmp', 'ng', `boot-${timestamp()}`)
            : path.resolve(process.cwd(), options.out),
        timeoutSec: options.timeoutSec,
    };
}

/** Reads `sdk.dir` from ng/local.properties; null when the file or the key is absent. */
function readLocalSdkDir() {
    const file = path.join(ngRoot, 'local.properties');
    let text;
    try {
        text = fs.readFileSync(file, 'utf8');
    } catch (error) {
        if (error.code === 'ENOENT') {
            return null;
        }
        throw error;
    }
    for (const raw of text.split(/\r?\n/)) {
        const match = /^\s*sdk\.dir\s*=\s*(.*)$/.exec(raw);
        if (match === null) {
            continue;
        }
        const value = match[1].trim().replace(/\\:/g, ':').replace(/\\\\/g, '\\');
        return value === '' ? null : path.normalize(value);
    }
    return null;
}

function resolveAdb() {
    const executable = process.platform === 'win32' ? 'adb.exe' : 'adb';
    const roots = [];
    for (const key of ['ANDROID_HOME', 'ANDROID_SDK_ROOT']) {
        const value = process.env[key];
        if (typeof value === 'string' && value.trim() !== '') {
            roots.push(value.trim());
        }
    }
    const local = readLocalSdkDir();
    if (local !== null) {
        roots.push(local);
    }
    if (process.platform === 'win32' && typeof process.env.LOCALAPPDATA === 'string' &&
        process.env.LOCALAPPDATA !== '') {
        roots.push(path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'));
    }
    const checked = [];
    for (const root of roots) {
        const candidate = path.join(root, 'platform-tools', executable);
        checked.push(candidate);
        if (fs.existsSync(candidate)) {
            return candidate;
        }
    }
    fail(
        `cannot find ${executable}. Install the Android platform-tools, set ` +
        `ANDROID_HOME/ANDROID_SDK_ROOT or fix ng/local.properties. ` +
        `Checked:\n  ${checked.join('\n  ')}`,
    );
}

function adbRun(adb, serial, args, timeoutMs) {
    const argv = serial === null ? args : ['-s', serial, ...args];
    const result = spawnSync(adb, argv, {
        encoding: 'utf8',
        timeout: timeoutMs,
        windowsHide: true,
        maxBuffer: 32 * 1024 * 1024,
    });
    const failure = result.error ?? null;
    const timedOut = failure !== null && failure.code === 'ETIMEDOUT';
    return {
        code: typeof result.status === 'number' ? result.status : null,
        stdout: typeof result.stdout === 'string' ? result.stdout : '',
        stderr: typeof result.stderr === 'string' ? result.stderr : '',
        timedOut,
        error: failure !== null && !timedOut ? failure : null,
        timeoutMs,
    };
}

function describeResult(result) {
    if (result.timedOut) {
        return `timed out after ${result.timeoutMs} ms`;
    }
    if (result.error !== null) {
        return `cannot run adb: ${result.error.message}`;
    }
    const parts = [`exit ${result.code}`];
    const stderr = result.stderr.trim();
    const stdout = result.stdout.trim();
    if (stderr !== '') {
        parts.push(`stderr: ${stderr}`);
    }
    if (stdout !== '') {
        parts.push(`stdout: ${stdout}`);
    }
    return parts.join('\n');
}

function parseDevices(output) {
    const devices = [];
    for (const line of output.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (trimmed === '' || trimmed.startsWith('List of devices') ||
            trimmed.startsWith('*') || trimmed.startsWith('adb server')) {
            continue;
        }
        const parts = trimmed.split(/\s+/);
        if (parts.length < 2) {
            continue;
        }
        devices.push({ serial: parts[0], state: parts[1] });
    }
    return devices;
}

function describeDevices(devices) {
    if (devices.length === 0) {
        return '(no devices)';
    }
    return devices.map((device) => `${device.serial} (${device.state})`).join(', ');
}

function selectDevice(devices, online, requested) {
    if (requested !== null) {
        const match = devices.find((device) => device.serial === requested);
        if (match === undefined) {
            fail(`--serial ${requested} is not in adb devices. Devices: ${describeDevices(devices)}`);
        }
        if (match.state !== 'device') {
            fail(
                `--serial ${requested} is ${match.state}, not online; allow USB debugging and ` +
                `rerun. Devices: ${describeDevices(devices)}`,
            );
        }
        return match;
    }
    if (online.length === 1) {
        return online[0];
    }
    if (online.length === 0) {
        fail(
            `no online adb device. Devices: ${describeDevices(devices)}. ` +
            'Connect the device and allow USB debugging.',
        );
    }
    fail(
        `more than one online adb device: ${online.map((device) => device.serial).join(', ')}; ` +
        'pass --serial <serial>',
    );
}

function createRun(options) {
    return {
        startedAt: nowIso(),
        serial: options.serial,
        apk: options.apk,
        apkSha256: null,
        versionName: null,
        versionCode: null,
        daemonPid: null,
        phases: [],
        active: null,
        adb: null,
        deviceInfo: null,
        bootstrapLog: null,
        pushed: false,
    };
}

function startPhase(run, name) {
    const phase = {
        name,
        startedAt: nowIso(),
        finishedAt: null,
        status: 'running',
        detail: null,
    };
    run.phases.push(phase);
    run.active = phase;
    console.log(`[boot] ${name}: start`);
    return phase;
}

function endPhase(run, status, detail = null) {
    const phase = run.active;
    if (phase === null) {
        throw new Error('endPhase called without a running phase');
    }
    phase.finishedAt = nowIso();
    phase.status = status;
    phase.detail = detail === null ? null : clip(detail);
    run.active = null;
    console.log(`[boot] ${phase.name}: ${status}${detail === null ? '' : ` (${oneLine(detail)})`}`);
}

/** Marks the phase that was running as failed; a pre-phase error becomes a failed device phase. */
function markFailure(run, message) {
    if (run.active !== null) {
        endPhase(run, 'failed', message);
        return;
    }
    const done = run.phases.find((phase) => phase.name === 'done');
    if (done !== undefined && done.status === 'passed') {
        done.status = 'failed';
        done.finishedAt = nowIso();
        done.detail = clip(message);
        return;
    }
    if (run.phases.length === 0) {
        run.phases.push({
            name: 'device',
            startedAt: run.startedAt,
            finishedAt: nowIso(),
            status: 'failed',
            detail: clip(message),
        });
    }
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

function readDeviceInfo(run) {
    const getprop = (name) => {
        const result = adbRun(run.adb, run.serial, ['shell', 'getprop', name], ADB_QUICK_TIMEOUT_MS);
        if (result.code !== 0) {
            fail(`adb shell getprop ${name} failed:\n${describeResult(result)}`);
        }
        return result.stdout.trim();
    };
    return {
        serial: getprop('ro.serialno') || run.serial,
        model: getprop('ro.product.model'),
        release: getprop('ro.build.version.release'),
        sdkInt: getprop('ro.build.version.sdk'),
    };
}

function runDevicePhase(run) {
    startPhase(run, 'device');
    run.adb = resolveAdb();
    let apkStat = null;
    try {
        apkStat = fs.statSync(run.apk);
    } catch (error) {
        apkStat = null;
    }
    if (apkStat === null || !apkStat.isFile()) {
        fail(
            `APK not found: ${run.apk}\n` +
            'build it first (gradlew.bat :app:assembleDebug) or pass --apk <path>',
        );
    }
    run.apkSha256 = sha256File(run.apk);
    const listed = adbRun(run.adb, null, ['devices', '-l'], ADB_QUICK_TIMEOUT_MS);
    if (listed.code !== 0) {
        fail(`adb devices -l failed:\n${describeResult(listed)}`);
    }
    const devices = parseDevices(listed.stdout);
    const online = devices.filter((device) => device.state === 'device');
    const selected = selectDevice(devices, online, run.serial);
    run.serial = selected.serial;
    run.deviceInfo = readDeviceInfo(run);
    endPhase(
        run,
        'passed',
        `serial=${run.deviceInfo.serial} model=${run.deviceInfo.model} ` +
        `build=${run.deviceInfo.release} sdk=${run.deviceInfo.sdkInt}`,
    );
}

function runUnlockPhase(run, options) {
    startPhase(run, 'unlock');
    const deadline = Date.now() + options.timeoutSec * 1000;
    let last = '(not read)';
    for (;;) {
        const result = adbRun(run.adb, run.serial, ['shell', 'dumpsys', 'user'], ADB_QUICK_TIMEOUT_MS);
        if (result.code === 0) {
            last = result.stdout.trim();
            if (last.includes('RUNNING_UNLOCKED')) {
                endPhase(run, 'passed', 'the user is running unlocked');
                return;
            }
        } else {
            last = describeResult(result);
        }
        if (Date.now() >= deadline) {
            break;
        }
        sleep(POLL_INTERVAL_MS);
    }
    fail(
        `the device user is not unlocked after ${options.timeoutSec}s; the bootstrap and the ` +
        `activation need an unlocked user. Unlock the device and rerun.\nLast dumpsys user:\n${last}`,
    );
}

function runPushPhase(run) {
    startPhase(run, 'push');
    const size = fs.statSync(run.apk).size;
    console.log(`[boot] pushing ${run.apk} (${size} bytes) to ${remoteApk}`);
    const result = adbRun(
        run.adb,
        run.serial,
        ['push', run.apk, remoteApk],
        ADB_PUSH_TIMEOUT_MS,
    );
    if (result.code !== 0) {
        fail(`adb push to ${remoteApk} failed:\n${describeResult(result)}`);
    }
    run.pushed = true;
    endPhase(run, 'passed', `pushed ${size} bytes to ${remoteApk}`);
}

function helperOutput(result) {
    const stdout = result.stdout.trim();
    const stderr = result.stderr.trim();
    if (stdout !== '' && stderr !== '') {
        return `${stderr}\n${stdout}`;
    }
    return stderr || stdout || '(no output)';
}

function bootstrapLog(run, command, result) {
    const exit = result.timedOut
        ? 'timed out'
        : result.error !== null
            ? `error (${result.error.message})`
            : result.code;
    return [
        `$ adb${run.serial === null ? '' : ` -s ${run.serial}`} shell ${command}`,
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

function removePushedApk(run) {
    if (!run.pushed) {
        return;
    }
    const result = adbRun(run.adb, run.serial, ['shell', 'rm', '-f', remoteApk], ADB_QUICK_TIMEOUT_MS);
    if (result.code !== 0) {
        console.warn(`[boot] warning: could not remove ${remoteApk} from the device`);
    }
}

function runBootstrapPhase(run) {
    startPhase(run, 'bootstrap');
    const command =
        `CLASSPATH=${remoteApk} app_process /system/bin --nice-name=tekit-adb ` +
        `${bootstrapClass} ${remoteApk}`;
    const result = adbRun(
        run.adb,
        run.serial,
        [
            'shell',
            `CLASSPATH=${remoteApk}`,
            'app_process',
            '/system/bin',
            '--nice-name=tekit-adb',
            bootstrapClass,
            remoteApk,
        ],
        ADB_BOOTSTRAP_TIMEOUT_MS,
    );
    run.bootstrapLog = bootstrapLog(run, command, result);
    try {
        if (result.timedOut) {
            fail(
                `the bootstrap helper did not finish within ` +
                `${Math.round(ADB_BOOTSTRAP_TIMEOUT_MS / 1000)}s; the engineering-mode session ` +
                'may be stuck. See bootstrap.log.',
            );
        }
        if (result.code !== 0) {
            fail(
                `the bootstrap helper failed (exit ${result.code}). Helper output:\n` +
                helperOutput(result),
            );
        }
        endPhase(run, 'passed', 'the helper exited 0');
    } finally {
        removePushedApk(run);
    }
}

function runInstallPhase(run) {
    startPhase(run, 'install');
    const pathResult = adbRun(
        run.adb,
        run.serial,
        ['shell', 'pm', 'path', appPackage],
        ADB_QUICK_TIMEOUT_MS,
    );
    const packagePaths = pathResult.stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter((line) => line.startsWith('package:'));
    if (pathResult.code !== 0 || packagePaths.length === 0) {
        fail(
            `${appPackage} is not installed after the bootstrap. adb shell pm path output:\n` +
            describeResult(pathResult),
        );
    }
    const dumpResult = adbRun(
        run.adb,
        run.serial,
        ['shell', 'dumpsys', 'package', appPackage],
        ADB_DUMPSYS_TIMEOUT_MS,
    );
    if (dumpResult.code !== 0) {
        fail(`adb shell dumpsys package ${appPackage} failed:\n${describeResult(dumpResult)}`);
    }
    const versionCodeText = /versionCode=(\d+)/.exec(dumpResult.stdout)?.[1];
    const versionName = /versionName=(\S+)/.exec(dumpResult.stdout)?.[1] ?? null;
    const versionCode = Number(versionCodeText);
    if (!Number.isSafeInteger(versionCode) || versionCode <= 0) {
        fail(
            `cannot read versionCode of ${appPackage} from dumpsys package. Head:\n` +
            dumpResult.stdout.split(/\r?\n/).slice(0, 20).join('\n'),
        );
    }
    if (versionName === null) {
        fail(
            `cannot read versionName of ${appPackage} from dumpsys package. Head:\n` +
            dumpResult.stdout.split(/\r?\n/).slice(0, 20).join('\n'),
        );
    }
    run.versionCode = versionCode;
    run.versionName = versionName;
    endPhase(run, 'passed', `versionName=${versionName} versionCode=${versionCode}`);
}

function findDaemonPid(run) {
    const pidof = adbRun(run.adb, run.serial, ['shell', 'pidof', daemonName], ADB_QUICK_TIMEOUT_MS);
    if (pidof.code === 0) {
        const pid = Number(pidof.stdout.trim());
        if (Number.isSafeInteger(pid) && pid > 0) {
            return pid;
        }
    }
    const ps = adbRun(run.adb, run.serial, ['shell', 'ps', '-A'], ADB_QUICK_TIMEOUT_MS);
    if (ps.code !== 0) {
        return null;
    }
    for (const line of ps.stdout.split(/\r?\n/)) {
        if (!line.includes(daemonName)) {
            continue;
        }
        const pid = Number(line.trim().split(/\s+/)[1]);
        if (Number.isSafeInteger(pid) && pid > 0) {
            return pid;
        }
    }
    return null;
}

function runDaemonPhase(run, options) {
    startPhase(run, 'daemon');
    const deadline = Date.now() + options.timeoutSec * 1000;
    for (;;) {
        const pid = findDaemonPid(run);
        if (pid !== null) {
            run.daemonPid = pid;
            endPhase(run, 'passed', `${daemonName} pid ${pid}`);
            return;
        }
        if (Date.now() >= deadline) {
            break;
        }
        sleep(POLL_INTERVAL_MS);
    }
    fail(
        `${daemonName} is not running after ${options.timeoutSec}s. The install likely succeeded ` +
        'but the daemon did not start; check activation and logcat. Open the App once so it ' +
        'activates the daemon, make sure the tekit accessibility service is enabled, then rerun.',
    );
}

function runDonePhase(run) {
    startPhase(run, 'done');
    endPhase(run, 'passed', 'all phases passed');
}

function execute(run, options) {
    runDevicePhase(run);
    runUnlockPhase(run, options);
    runPushPhase(run);
    runBootstrapPhase(run);
    runInstallPhase(run);
    runDaemonPhase(run, options);
    runDonePhase(run);
}

function summaryJson(run, outDir) {
    const summary = {
        startedAt: run.startedAt,
        finishedAt: nowIso(),
        serial: run.serial,
        apk: run.apk,
        apkSha256: run.apkSha256,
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
        diagnosticsDir: outDir,
    };
    return `${JSON.stringify(summary, null, 2)}\n`;
}

function writeSummary(run, outDir) {
    fs.writeFileSync(path.join(outDir, 'summary.json'), summaryJson(run, outDir));
}

/** A device probe for the failed-run scene; never throws, so one broken probe keeps the others. */
function snapshot(run, args, timeoutMs, serial = run.serial) {
    if (run.adb === null) {
        return { ok: false, text: 'adb was not resolved' };
    }
    const result = adbRun(run.adb, serial, args, timeoutMs);
    return {
        ok: result.code === 0,
        text: result.code === 0 ? result.stdout.trim() : describeResult(result),
    };
}

function block(title, result) {
    const body = !result.ok
        ? `(failed: ${result.text})`
        : (result.text === '' ? '(empty)' : result.text);
    return `# ${title}\n${body}\n`;
}

function deviceSnapshot(run) {
    const parts = [
        block('adb devices -l', snapshot(run, ['devices', '-l'], DIAGNOSTICS_TIMEOUT_MS, null)),
    ];
    for (const prop of [
        'ro.build.version.release',
        'ro.build.version.sdk',
        'ro.product.model',
        'ro.product.cpu.abi',
    ]) {
        parts.push(block(
            `getprop ${prop}`,
            snapshot(run, ['shell', 'getprop', prop], DIAGNOSTICS_TIMEOUT_MS),
        ));
    }
    return parts.join('\n');
}

function packageSnapshot(run) {
    const pmPath = snapshot(run, ['shell', 'pm', 'path', appPackage], DIAGNOSTICS_TIMEOUT_MS);
    const dump = snapshot(
        run,
        ['shell', 'dumpsys', 'package', appPackage],
        ADB_DUMPSYS_TIMEOUT_MS,
    );
    let dumpBody;
    if (!dump.ok) {
        dumpBody = `(failed: ${dump.text})`;
    } else {
        const lines = dump.text.split(/\r?\n/);
        dumpBody = lines.length <= MAX_DUMPSYS_LINES
            ? dump.text
            : lines.slice(-MAX_DUMPSYS_LINES).join('\n');
    }
    return `${block(`pm path ${appPackage}`, pmPath)}\n` +
        `# dumpsys package ${appPackage} (tail ${MAX_DUMPSYS_LINES} lines)\n${dumpBody}\n`;
}

function settingsSnapshot(run) {
    const queries = [
        ['settings get secure enabled_accessibility_services',
            ['shell', 'settings', 'get', 'secure', 'enabled_accessibility_services']],
        ['settings get global install_whitelist',
            ['shell', 'settings', 'get', 'global', 'install_whitelist']],
        ['appops get app.tekit ACTIVATE_VPN',
            ['shell', 'appops', 'get', appPackage, 'ACTIVATE_VPN']],
    ];
    return queries
        .map(([title, args]) => block(title, snapshot(run, args, DIAGNOSTICS_TIMEOUT_MS)))
        .join('\n');
}

function processesSnapshot(run) {
    const ps = snapshot(run, ['shell', 'ps', '-A'], DIAGNOSTICS_TIMEOUT_MS);
    if (!ps.ok) {
        return `# ps -A\n(failed: ${ps.text})\n`;
    }
    const matching = ps.text
        .split(/\r?\n/)
        .filter((line) => /tekit|app\.tekit|sprd\.engineermode/.test(line));
    const body = matching.length === 0 ? '(no matching processes)' : matching.join('\n');
    return `# ps -A lines containing tekit, app.tekit or sprd.engineermode\n${body}\n`;
}

function logcatSnapshot(run) {
    const result = snapshot(
        run,
        [
            'shell', 'logcat', '-d', '-v', 'threadtime', '-s',
            'tekit-adb:V', 'tekit-daemon:V', 'AndroidRuntime:E',
            'ActivityManager:I', 'PackageManager:I',
        ],
        ADB_LOGCAT_TIMEOUT_MS,
    );
    if (!result.ok) {
        return `# logcat\n(failed: ${result.text})\n`;
    }
    const lines = result.text.split(/\r?\n/);
    const tail = lines.length <= MAX_LOGCAT_LINES ? lines : lines.slice(-MAX_LOGCAT_LINES);
    return `# logcat (last ${MAX_LOGCAT_LINES} lines)\n${tail.join('\n')}\n`;
}

function failureReadme(run, message) {
    const failed = run.phases.find((phase) => phase.status === 'failed');
    const failedName = failed?.name ?? 'setup';
    const steps = NEXT_STEPS[failedName] ?? NEXT_STEPS.setup;
    return [
        'tekit ng boot installer: the run failed.',
        '',
        `Failed phase: ${failedName}`,
        message.trim(),
        '',
        'What to try:',
        steps,
        '',
        'Files in this directory:',
        '- summary.json: every phase with start/end/status/detail',
        '- device.txt: adb devices -l and the device build properties',
        '- package.txt: pm path / dumpsys package app.tekit',
        '- settings.txt: accessibility services, install whitelist, ACTIVATE_VPN AppOp',
        '- processes.txt: ps -A lines for tekit, app.tekit and sprd.engineermode',
        '- logcat.txt: tekit-adb, tekit-daemon, AndroidRuntime, ActivityManager and PackageManager',
        '- bootstrap.log: the helper command with its exit status, stdout and stderr',
        '',
    ].join('\n');
}

function writeSceneFile(outDir, name, content) {
    try {
        fs.writeFileSync(path.join(outDir, name), content);
    } catch (error) {
        console.error(
            `[boot] cannot write ${name}: ${error instanceof Error ? error.message : String(error)}`,
        );
    }
}

function writeFailureScene(run, outDir, message) {
    writeSceneFile(outDir, 'summary.json', summaryJson(run, outDir));
    writeSceneFile(outDir, 'device.txt', deviceSnapshot(run));
    writeSceneFile(outDir, 'package.txt', packageSnapshot(run));
    writeSceneFile(outDir, 'settings.txt', settingsSnapshot(run));
    writeSceneFile(outDir, 'processes.txt', processesSnapshot(run));
    writeSceneFile(outDir, 'logcat.txt', logcatSnapshot(run));
    writeSceneFile(outDir, 'README.txt', failureReadme(run, message));
    const bootstrap = run.bootstrapLog === null
        ? '# the bootstrap phase did not run\n'
        : run.bootstrapLog;
    writeSceneFile(outDir, 'bootstrap.log', bootstrap);
}

function printSuccess(run, outDir) {
    console.log('');
    console.log(`boot: success on ${run.serial}`);
    console.log(`  ${appPackage} ${run.versionName} (versionCode ${run.versionCode})`);
    console.log(`  ${daemonName} pid ${run.daemonPid}`);
    console.log(`  summary: ${path.join(outDir, 'summary.json')}`);
}

function printFailure(run, message, outDir) {
    const failed = run.phases.find((phase) => phase.status === 'failed');
    console.error('');
    console.error(`boot: failed at ${failed?.name ?? 'setup'}`);
    console.error(message);
    console.error(`boot: diagnostics: ${outDir}`);
}

function main(argv) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        const message = error instanceof UsageError ? error.message : String(error);
        console.error(`boot: ${message}`);
        console.error('');
        console.error(USAGE);
        return 1;
    }
    if (options.help) {
        console.log(USAGE);
        return 0;
    }
    try {
        fs.mkdirSync(options.outDir, { recursive: true });
    } catch (error) {
        console.error(
            `boot: cannot create the diagnostics directory ${options.outDir}: ` +
            `${error instanceof Error ? error.message : String(error)}`,
        );
        return 1;
    }

    const run = createRun(options);
    try {
        execute(run, options);
        writeSummary(run, options.outDir);
        printSuccess(run, options.outDir);
        return 0;
    } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        if (!(error instanceof BootError)) {
            console.error(error instanceof Error ? error.stack : message);
        }
        markFailure(run, message);
        skipUnfinished(run);
        writeFailureScene(run, options.outDir, message);
        printFailure(run, message, options.outDir);
        return 1;
    }
}

process.exitCode = main(process.argv.slice(2));
