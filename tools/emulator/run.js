#!/usr/bin/env node
'use strict';

const { spawn } = require('node:child_process');
const { randomInt } = require('node:crypto');
const { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } = require('node:fs');
const net = require('node:net');
const path = require('node:path');
const { performance } = require('node:perf_hooks');
const { setTimeout: delay } = require('node:timers/promises');
const { parseArgs } = require('node:util');
const { apkSha256, isPrimaryReceiptLine, parsePrimaryReceipt } = require('../../boot/installer/primary-receipt');
const { runRealPrimaryUpdateSmoke } = require('./primary-update');

const avds = new Map([
    ['tekit28_test', { api: '28', systemInstaller: 'com.google.android.packageinstaller', restoreInstaller: true }],
    ['tekit28_aosp', { api: '28', systemInstaller: 'com.android.packageinstaller' }],
    ['tekit36', { api: '36' }],
]);
const windows = process.platform === 'win32';
const loopback = '127.0.0.1';
const adbTimeout = 10_000;
const installTimeout = 120_000;
const cleanupTimeout = 5_000;
const vpnSettleTimeout = 25_000;
const vpnPollInterval = 250;
const outputLimit = 8 * 1024 * 1024;
const managedProfileFixture = '/data/local/tmp/tekit-managed-profile-smoke.apk';
const profileInstallFixture = '/data/local/tmp/tekit-install-fixture.apk';
const profileInstallFixturePackage = 'app.tekit.fixture';
const primaryUpdateFixture = '/data/local/tmp/tekit-primary-update.apk';
const primaryUpdateBaseline = { versionCode: 110, versionName: 'tekit', productVersion: '0.0.1' };
const managedProfileEntry = 'app.tekit.adb.ManagedProfileSmokeMain';
const appInstrumentationRunner = 'app.tekit.test/androidx.test.runner.AndroidJUnitRunner';
const listUsers = ['shell', 'pm', 'list', 'users'];
const listMainUserPackageInventory = ['shell', 'pm', 'list', 'packages', '-u', '--user', '0'];
const managedProfilePointer = 'tekit_managed_profile_user';
const invalidProfilePointer = 'invalid';
const nonexistentProfileUser = '99999';
const managedProfileDeletionTag = 'tekit-daemon-managed-profile-delete';

const usage = `Usage:
  node tools/emulator/run.js --avd <tekit28_test|tekit28_aosp|tekit36> --smoke
  node tools/emulator/run.js --avd <tekit28_aosp|tekit28_test> --daemon-lock-smoke --test-apk <daemon-debug-androidTest.apk>
  node tools/emulator/run.js --avd <tekit28_test|tekit28_aosp|tekit36> --test-apk <file> --runner <package/runner> [--target-apk <file>]
  node tools/emulator/run.js --avd <tekit28_test|tekit28_aosp> --managed-profile-smoke --target-apk <app-debug.apk> [--existing-apk | --locked-preflight | --test-apk <app-debug-androidTest.apk> [--vpn-smoke [--host-install] | --blocked-install-apk <file> [--host-install] | --confirmed-install-apk <file>]]
  node tools/emulator/run.js --avd <tekit28_test|tekit28_aosp> --managed-profile-smoke --target-apk <baseline app-debug.apk> --test-apk <app-debug-androidTest.apk> --update-apk <candidate app-debug.apk> --daemon-test-apk <daemon-debug-androidTest.apk> --update-product-version <version>

Options:
  --sdk <dir>              Android SDK directory
  --boot-timeout <seconds>  Emulator startup deadline (default 240)
  --test-timeout <seconds>  Device test deadline (default 180)
  --existing-apk           Deploy with the target APK already installed for Main User
  --locked-preflight       Check deployment rejection on the lock screen before normal deployment
  --vpn-smoke              Enable VPN checks in the managed profile test with both APKs
  --blocked-install-apk    Stage an app.tekit.fixture APK to test work profile install policy rejection
  --host-install           Deploy through the host installer for the VPN or blocked-install smoke
  --real-update            Use the real Daemon installer and successor in the Primary update smoke
  --confirmed-install-apk  Stage an app.tekit.fixture APK to test work profile install confirmation`;

function seconds(value, option) {
    const number = Number(value);
    if (!/^\d+$/.test(value) || !Number.isSafeInteger(number) || number < 1 || number > 1800) {
        throw new Error(`--${option} must be an integer from 1 to 1800`);
    }
    return number * 1000;
}

function parseOptions(args) {
    const { values } = parseArgs({
        args,
        options: {
            help: { type: 'boolean', short: 'h' },
            avd: { type: 'string' },
            smoke: { type: 'boolean' },
            'daemon-lock-smoke': { type: 'boolean' },
            'managed-profile-smoke': { type: 'boolean' },
            'existing-apk': { type: 'boolean' },
            'locked-preflight': { type: 'boolean' },
            'vpn-smoke': { type: 'boolean' },
            'blocked-install-apk': { type: 'string' },
            'host-install': { type: 'boolean' },
            'confirmed-install-apk': { type: 'string' },
            'update-apk': { type: 'string' },
            'real-update': { type: 'boolean' },
            'daemon-test-apk': { type: 'string' },
            'update-product-version': { type: 'string' },
            'test-apk': { type: 'string' },
            'target-apk': { type: 'string' },
            runner: { type: 'string' },
            sdk: { type: 'string' },
            'boot-timeout': { type: 'string', default: '240' },
            'test-timeout': { type: 'string' },
        },
    });
    if (values.help) return { help: true };
    const device = avds.get(values.avd);
    if (!device) throw new Error('--avd must be tekit28_test, tekit28_aosp or tekit36');
    const updateOptions = ['update-apk', 'daemon-test-apk', 'update-product-version'];
    for (const option of [
        'sdk', 'test-apk', 'target-apk', 'runner', 'blocked-install-apk', 'confirmed-install-apk', ...updateOptions,
    ]) {
        if (values[option] !== undefined && !values[option].trim()) {
            throw new Error(`--${option} requires a nonempty value`);
        }
    }
    const managedProfileSmoke = Boolean(values['managed-profile-smoke']);
    const daemonLockSmoke = Boolean(values['daemon-lock-smoke']);
    const existingApk = Boolean(values['existing-apk']);
    const lockedPreflight = Boolean(values['locked-preflight']);
    const vpnSmoke = Boolean(values['vpn-smoke']);
    const blockedInstallApk = values['blocked-install-apk'];
    const confirmedInstallApk = values['confirmed-install-apk'];
    const hostInstall = Boolean(values['host-install']);
    const updateApk = values['update-apk'];
    const realUpdate = Boolean(values['real-update']);
    const daemonTestApk = values['daemon-test-apk'];
    const updateProductVersion = values['update-product-version'];
    if (existingApk) {
        if (device.api !== '28' || !managedProfileSmoke || !values['target-apk']) {
            throw new Error('--existing-apk requires an Android 9 test AVD with --managed-profile-smoke and --target-apk');
        }
        const conflict = ['locked-preflight', 'test-apk', 'runner', 'smoke', 'daemon-lock-smoke', 'vpn-smoke',
            'blocked-install-apk', 'confirmed-install-apk', 'host-install', 'real-update', ...updateOptions]
            .find((option) => values[option]);
        if (conflict) throw new Error(`--existing-apk cannot be combined with --${conflict}`);
    }
    if (realUpdate || updateOptions.some((option) => values[option] !== undefined)) {
        if (device.api !== '28' || !managedProfileSmoke || !values['target-apk'] || !values['test-apk'] ||
                !updateApk || !daemonTestApk || !updateProductVersion) {
            throw new Error('Primary update smoke requires an Android 9 test AVD with --managed-profile-smoke, ' +
                '--target-apk, --test-apk, --update-apk, --daemon-test-apk and --update-product-version');
        }
        const conflict = ['smoke', 'daemon-lock-smoke', 'runner', 'locked-preflight', 'vpn-smoke',
            'blocked-install-apk', 'confirmed-install-apk', 'host-install'].find((option) => values[option]);
        if (conflict) throw new Error(`Primary update smoke cannot be combined with --${conflict}`);
        if (!/^(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}$/.test(updateProductVersion) ||
                updateProductVersion === primaryUpdateBaseline.productVersion) {
            throw new Error('--update-product-version must be a canonical dotted product version different from ' +
                primaryUpdateBaseline.productVersion);
        }
    }
    if (hostInstall && (!managedProfileSmoke || !values['target-apk'] || !values['test-apk'] ||
            (!vpnSmoke && !blockedInstallApk))) {
        throw new Error('--host-install requires --managed-profile-smoke with --target-apk, --test-apk and ' +
            'either --vpn-smoke or --blocked-install-apk');
    }
    const [check, conflictingCheck] = ['locked-preflight', 'confirmed-install-apk', 'blocked-install-apk', 'vpn-smoke']
        .filter((option) => values[option]);
    if (check && !lockedPreflight && (!managedProfileSmoke || !values['test-apk'])) {
        throw new Error(`--${check} requires --managed-profile-smoke with --target-apk and --test-apk`);
    }
    if (conflictingCheck) {
        throw new Error(`--${check} cannot be combined with --${conflictingCheck}`);
    }
    if (lockedPreflight) {
        if (!managedProfileSmoke || !values['target-apk']) {
            throw new Error('--locked-preflight requires --managed-profile-smoke with --target-apk');
        }
        if (values['test-apk']) throw new Error('--locked-preflight cannot be combined with --test-apk');
    }
    if (daemonLockSmoke) {
        if (device.api !== '28' || !values['test-apk'] || values.runner || values['target-apk'] ||
                values.smoke || managedProfileSmoke) {
            throw new Error('--daemon-lock-smoke requires only --test-apk on an Android 9 test AVD');
        }
    } else if (values.smoke) {
        if (managedProfileSmoke || values['test-apk'] || values['target-apk'] || values.runner) {
            throw new Error('--smoke cannot be combined with device test options');
        }
    } else if (managedProfileSmoke) {
        if (device.api !== '28') throw new Error('--managed-profile-smoke requires tekit28_test or tekit28_aosp');
        if (!values['target-apk'] || values.runner) {
            throw new Error('--managed-profile-smoke requires --target-apk and selects its own instrumentation runner');
        }
    } else if (!values['test-apk'] || !values.runner) {
        throw new Error('instrumentation requires --test-apk and --runner');
    }
    if (values.runner && !/^[A-Za-z_]\w*(?:\.\w+)*\/\.?[A-Za-z_]\w*(?:\.\w+)*$/.test(values.runner)) {
        throw new Error('--runner must be an Android package/runner component');
    }

    return {
        avd: values.avd,
        ...device,
        daemonLockSmoke,
        managedProfileSmoke,
        existingApk,
        lockedPreflight,
        vpnSmoke,
        blockedInstallApk,
        hostInstall,
        confirmedInstallApk,
        updateApk,
        realUpdate,
        daemonTestApk,
        updateProductVersion,
        sdk: values.sdk,
        testApk: values['test-apk'],
        targetApk: values['target-apk'],
        runner: values.runner,
        bootTimeout: seconds(values['boot-timeout'], 'boot-timeout'),
        testTimeout: seconds(values['test-timeout'] ?? (vpnSmoke ? '270' : '180'), 'test-timeout'),
    };
}

// Windows adb can emit CR CR LF when relaying an emulator console reply.
function adbLines(output) {
    return output.split(/\r*\n/);
}

function instrumentationCount(stdout) {
    const completed = new Set();
    let testClass;
    let testName;
    let finalCode;
    let summaryCount;
    for (const line of adbLines(stdout)) {
        if (line.startsWith('INSTRUMENTATION_FAILED:') ||
            line.startsWith('INSTRUMENTATION_ABORTED:') ||
            /^\s*FAILURES!!!\s*$/.test(line) ||
            /^INSTRUMENTATION_RESULT: (?:shortMsg|longMsg)=/.test(line)) {
            throw new Error('instrumentation runner reported an error');
        }
        const status = /^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$/.exec(line);
        const result = /^INSTRUMENTATION_CODE: (-?\d+)\s*$/.exec(line);
        const summary = /^(?:INSTRUMENTATION_RESULT: stream=)?\s*OK \((\d+) tests?\)\s*$/.exec(line);
        if (result) finalCode = Number(result[1]);
        if (summary) summaryCount = Number(summary[1]);
        const field = /^INSTRUMENTATION_STATUS: (class|test)=(\S+)\s*$/.exec(line);
        if (field?.[1] === 'class') testClass = field[2];
        if (field?.[1] === 'test') testName = field[2];
        if (status) {
            const code = Number(status[1]);
            if (code === 0 && testClass && testName) completed.add(`${testClass}#${testName}`);
            if (code < 0 && code !== -3 && code !== -4) {
                throw new Error(`instrumentation reported a failed test (status ${code})`);
            }
            testClass = undefined;
            testName = undefined;
        }
    }
    if (finalCode !== -1 || !(summaryCount > 0) || completed.size === 0) {
        throw new Error('instrumentation did not finish successfully with at least one passing test');
    }
    return completed.size;
}

function localSdk() {
    try {
        const properties = readFileSync(path.join(__dirname, '../../local.properties'), 'utf8');
        return /^\s*sdk\.dir\s*=\s*(.+)$/m.exec(properties)?.[1].trim()
            .replace(/\\u([0-9a-fA-F]{4})|\\([\\:= !#])/g, (_, hex, escaped) =>
                hex ? String.fromCharCode(parseInt(hex, 16)) : escaped);
    } catch (error) {
        if (error.code !== 'ENOENT') throw error;
        return undefined;
    }
}

function requireFile(file) {
    const resolved = path.resolve(file);
    if (!statSync(resolved).isFile()) throw new Error(`Expected a file at ${resolved}`);
    return resolved;
}

async function pinPrimaryUpdateApks(baseline, candidate, directory) {
    const target = path.join(directory, 'primary-baseline.apk');
    const updateApk = path.join(directory, 'primary-update.apk');
    copyFileSync(baseline, target);
    copyFileSync(candidate, updateApk);
    const [baselineSha256, updateSha256] = await Promise.all([apkSha256(target), apkSha256(updateApk)]);
    if (baselineSha256 === updateSha256) {
        throw new Error('Primary update smoke requires different baseline and candidate APK SHA-256 digests');
    }
    return { target, updateApk, updateSha256 };
}

function command(file, args, timeout, signal, env) {
    const label = [path.basename(file), ...args].join(' ');
    signal?.throwIfAborted();
    return new Promise((resolve, reject) => {
        const child = spawn(file, args, { env, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
        let stdout = '';
        let stderr = '';
        let settled = false;

        function finish(error, code) {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            signal?.removeEventListener('abort', abort);
            child.stdout.destroy();
            child.stderr.destroy();
            child.unref();
            if (error) {
                reject(new Error(`${label}: ${error.message}\n${(stdout + stderr).slice(-4000)}`.trimEnd()));
            } else {
                resolve({ code, stdout, stderr });
            }
        }

        function stop(error) {
            child.kill('SIGKILL');
            finish(error);
        }

        function abort() {
            stop(signal.reason);
        }

        const timer = setTimeout(() => stop(new Error(`timed out after ${timeout} ms`)), timeout);
        signal?.addEventListener('abort', abort, { once: true });
        child.once('error', finish);
        child.once('close', (code) => finish(null, code));
        child.stdout.setEncoding('utf8').on('data', (chunk) => {
            stdout += chunk;
            if (stdout.length > outputLimit) stop(new Error('stdout limit exceeded'));
        });
        child.stderr.setEncoding('utf8').on('data', (chunk) => {
            stderr += chunk;
            if (stderr.length > outputLimit) stop(new Error('stderr limit exceeded'));
        });
    });
}

function listen(port, connection) {
    const server = net.createServer(connection);
    return new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen({ port, host: loopback, exclusive: true }, () => resolve(server));
    });
}

async function reservePorts() {
    const preferred = randomInt(16);
    for (let offset = 0; offset < 16; offset += 1) {
        const port = 5554 + 2 * ((preferred + offset) % 16);
        let consolePort;
        try {
            consolePort = await listen(port, (socket) => socket.destroy());
            const adbPort = await listen(port + 1, (socket) => socket.destroy());
            return { port, release: () => { consolePort.close(); adbPort.close(); } };
        } catch (error) {
            consolePort?.close();
            if (error.code !== 'EADDRINUSE' && error.code !== 'EACCES') throw error;
        }
    }
    throw new Error('No free emulator console/ADB port pair');
}

async function consoleReport(port) {
    const sockets = new Set();
    let reported = false;
    const server = await listen(0, (socket) => {
        sockets.add(socket);
        let data = '';
        socket.setEncoding('utf8');
        socket.setTimeout(2000, () => socket.destroy());
        socket.on('error', () => socket.destroy());
        socket.on('close', () => sockets.delete(socket));
        socket.on('data', (chunk) => {
            data += chunk;
            if (data.length > 16) socket.destroy();
        });
        socket.on('end', () => {
            if (data.trim() === String(port)) reported = true;
        });
    });
    return {
        port: server.address().port,
        received: () => reported,
        close: () => {
            for (const socket of sockets) socket.destroy();
            server.close();
        },
    };
}

function launchEmulator(file, args, controller, env) {
    const child = spawn(file, args, {
        detached: !windows,
        windowsHide: true,
        stdio: ['ignore', 'pipe', 'pipe'],
        env,
    });
    let logs = '';
    const addLog = (chunk) => { logs = (logs + chunk).slice(-16_000); };
    child.stdout.setEncoding('utf8').on('data', addLog);
    child.stderr.setEncoding('utf8').on('data', addLog);
    child.once('error', (error) => controller.abort(error));
    child.once('exit', (code, signal) => {
        controller.abort(new Error(`Emulator exited (${signal ?? code})`));
    });
    return { child, logs: () => logs.trim() };
}

function isRunning(child) {
    return child.pid && child.exitCode === null && child.signalCode === null;
}

async function stopEmulator(child) {
    try {
        if (!isRunning(child)) return;
        if (windows) {
            const taskkill = path.join(process.env.SystemRoot ?? 'C:\\Windows', 'System32', 'taskkill.exe');
            const { code, stderr, stdout } = await command(taskkill,
                ['/PID', String(child.pid), '/T', '/F'], cleanupTimeout);
            if (code !== 0 && isRunning(child)) {
                throw new Error(`Emulator PID ${child.pid} cleanup failed: ${stderr || stdout}`);
            }
        } else {
            try {
                process.kill(-child.pid, 'SIGKILL');
            } catch (error) {
                if (error.code !== 'ESRCH') throw error;
            }
        }
        const deadline = performance.now() + cleanupTimeout;
        while (isRunning(child) && performance.now() < deadline) await delay(100);
        if (isRunning(child)) throw new Error(`Emulator PID ${child.pid} did not exit`);
    } finally {
        child.stdout.destroy();
        child.stderr.destroy();
        child.unref();
    }
}

async function waitForBoot(adb, report, options, signal) {
    const deadline = performance.now() + options.bootTimeout;
    let reason = 'waiting for the emulator console port report';
    const probe = async (args) => {
        const remaining = Math.ceil(deadline - performance.now());
        if (remaining < 1) throw new Error('boot deadline reached');
        const result = await adb(args, Math.min(adbTimeout, remaining));
        if (result.code !== 0) throw new Error((result.stderr || result.stdout).trim());
        return result.stdout.trim();
    };
    while (performance.now() < deadline) {
        signal.throwIfAborted();
        if (report.received()) {
            let ready = false;
            try {
                const name = await probe(['emu', 'avd', 'name']);
                const lines = adbLines(name);
                if (lines.at(-1) !== 'OK') throw new Error(name || 'AVD console is not ready');
                if (lines[0] !== options.avd) {
                    throw new Error(`Expected console for ${options.avd}, received ${lines[0]}`);
                }
                const boot = await probe(['shell', 'getprop', 'sys.boot_completed']);
                if (boot !== '1') throw new Error('Android framework boot is incomplete');
                const api = await probe(['shell', 'getprop', 'ro.build.version.sdk']);
                if (api !== options.api) throw new Error(`Expected API ${options.api}, received ${api}`);
                const platform = await probe(['shell', 'pm', 'path', 'android']);
                if (!platform.startsWith('package:')) throw new Error('Android package manager is not ready');
                ready = true;
            } catch (error) {
                signal.throwIfAborted();
                reason = error.message;
            }
            if (ready) return options.api === '28' ? verifyApi28Image(probe, options) : undefined;
        }
        await delay(Math.max(0, Math.min(1000, deadline - performance.now())), undefined, { signal });
    }
    throw new Error(`Boot timed out after ${options.bootTimeout / 1000}s (${reason})`);
}

async function verifyApi28Image(probe, { avd, systemInstaller }) {
    const abi = await probe(['shell', 'getprop', 'ro.product.cpu.abi']);
    const fingerprint = await probe(['shell', 'getprop', 'ro.build.fingerprint']);
    if (!/^\S+$/.test(abi) || !/^\S+$/.test(fingerprint)) {
        throw new Error('Could not read the API 28 image ABI and build fingerprint');
    }
    if (avd === 'tekit28_aosp') {
        if (abi !== 'x86_64') throw new Error(`Expected x86_64 for ${avd}, received ${abi}`);
        const packages = new Set(adbLines(await probe(['shell', 'pm', 'list', 'packages', '--user', '0'])));
        if (!packages.has('package:android') || !packages.has(`package:${systemInstaller}`)) {
            throw new Error(`Expected ${systemInstaller} in the Main User package list for ${avd}`);
        }
        if (packages.has('package:com.google.android.gms')) {
            throw new Error(`Google Play Services is installed for Main User on ${avd}`);
        }
    }
    return { abi, fingerprint };
}

function emulatorArguments(avd, port, reportPort, userdataImage) {
    return [
        '-avd', avd, '-port', String(port), '-report-console', `tcp:${reportPort},max=5`,
        '-read-only', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'software',
        ...(userdataImage ? ['-data', userdataImage] : []),
    ];
}

function requireOnlyMainUser(output) {
    const lines = adbLines(output.trim()).map((line) => line.trim());
    if (lines.length !== 2 || lines[0] !== 'Users:' || !/^UserInfo\{0:[^{}]+:[\da-f]+\}(?: running)?$/i.test(lines[1])) {
        throw new Error(`Expected only Android user 0, received ${output.trim()}`);
    }
}

function requireDeploymentRejection({ stdout, stderr }, expected) {
    const reports = (output) => adbLines(output)
        .filter((line) => /^\s*(?:MANAGED_PROFILE_|tekit-adb: primary-ready)/.test(line));
    const markers = reports(stdout);
    if (markers.length !== 1 || markers[0] !== expected || reports(stderr).length !== 0) {
        throw new Error(`Expected only ${expected} from the deployment rejection check`);
    }
}

function requireManagedProfileSuccess(output, targetSha256, { verifyRelaunch, expectedVersion, existingApk } = {}) {
    const lines = adbLines(output);
    const reports = lines.filter((line) => line.startsWith('MANAGED_PROFILE_SMOKE_OK'));
    const report = reports.length === 1 &&
        /^MANAGED_PROFILE_SMOKE_OK user=([1-9]\d{0,4}) retained=(?:[1-9]|1[0-4]) primaryVersionCode=([1-9]\d{0,9})$/.exec(reports[0]);
    if (!report || Number(report[2]) > 2_147_483_647) {
        throw new Error('The managed profile test did not report a verified profile and a ready Primary version');
    }
    const user = report[1];
    const userId = Number(user);
    const versionCode = Number(report[2]);
    const completion = lines.indexOf(reports[0]);
    const ready = lines.flatMap((line, index) => isPrimaryReceiptLine(line)
        ? [{ index, receipt: parsePrimaryReceipt(line) }]
        : []);
    if (ready.length !== (verifyRelaunch ? 2 : 1) || ready.at(-1).index >= completion ||
        ready.some(({ receipt }) => receipt?.userId !== userId || receipt.versionCode !== versionCode ||
            receipt.productVersion !== ready[0].receipt.productVersion)) {
        throw new Error(`Expected matching Primary deployment receipts for work profile user ${user}`);
    }
    for (const { receipt } of ready) {
        if (receipt.sha256 !== targetSha256) {
            throw new Error(`Expected Primary APK SHA-256 ${targetSha256} for work profile user ${user}, ` +
                `received ${receipt.sha256}`);
        }
        if (expectedVersion && (receipt.versionCode !== expectedVersion.versionCode ||
                receipt.versionName !== expectedVersion.versionName ||
                receipt.productVersion !== expectedVersion.productVersion)) {
            throw new Error(`Expected baseline Primary versionCode=${expectedVersion.versionCode} ` +
                `versionName=${expectedVersion.versionName} productVersion=${expectedVersion.productVersion}, ` +
                `received versionCode=${receipt.versionCode} versionName=${receipt.versionName} ` +
                `productVersion=${receipt.productVersion}`);
        }
    }
    if (existingApk) {
        const markers = lines.filter((line) => line.trimStart().startsWith('MANAGED_PROFILE_EXISTING_APK_OK'));
        const marker = lines.indexOf(markers[0]);
        if (markers.length !== 1 || markers[0] !== `MANAGED_PROFILE_EXISTING_APK_OK user=${user}` ||
                marker <= ready[0].index || marker >= completion) {
            throw new Error(`Expected existing APK verification after Primary readiness for work profile user ${user}`);
        }
    } else if (verifyRelaunch) {
        const interrupted = lines.filter((line) => line.startsWith('MANAGED_PROFILE_START_INTERRUPTED'));
        if (interrupted.length !== 1 || interrupted[0] !== `MANAGED_PROFILE_START_INTERRUPTED user=${user}` ||
            lines.indexOf(interrupted[0]) >= ready[0].index) {
            throw new Error(`Expected an interrupted first start before Primary readiness for work profile user ${user}`);
        }
        const relaunch = lines.indexOf(`MANAGED_PROFILE_RELAUNCH_OK user=${user}`);
        const reinstall = lines.indexOf(`MANAGED_PROFILE_REINSTALL_OK user=${user}`);
        if (ready[0].index >= relaunch || relaunch >= ready[1].index ||
            ready[1].index >= reinstall || reinstall >= completion) {
            throw new Error(`Expected a Primary relaunch and reinstall for work profile user ${user}`);
        }
    }
    return user;
}

function crossProfileInstrumentationArguments(profileUser, vpnSmoke, hostInstall, companionRestart) {
    return [
        'shell', 'am', 'instrument', '--user', '0', '-w', '-r', '-e', 'managedProfileUser', profileUser,
        ...(vpnSmoke ? ['-e', 'vpnSmoke', 'true'] : ['-e', 'profileAvailabilitySmoke', 'true']),
        ...(hostInstall ? ['-e', 'hostInstall', 'true'] : []),
        ...(companionRestart ? ['-e', 'companionRestart', 'true'] : []),
        '-e', 'class', 'app.tekit.sharing.CrossProfileStatusSharingInstrumentedTest',
        appInstrumentationRunner,
    ];
}

function requireInstrumentationReports(output, scenario, reports) {
    const count = instrumentationCount(output);
    const lines = adbLines(output);
    for (const report of reports) {
        if (!lines.includes(`INSTRUMENTATION_STATUS: ${report}`)) {
            throw new Error(`${scenario} instrumentation did not report ${report}`);
        }
    }
    return count;
}

function standaloneInstrumentationCount(output, runner) {
    return runner === appInstrumentationRunner
        ? requireInstrumentationReports(output, 'Single-user App', [
            'tekitDaemonHandshake=passed', 'tekitCompanionSetupReply=passed', 'tekitCompanionPartialSetup=passed',
            'tekitDaemonDispatch=passed',
        ])
        : instrumentationCount(output);
}

function requireCrossProfileInstrumentationSuccess(output, vpnSmoke, hostInstall) {
    const required = vpnSmoke
        ? ['tekitVpnSmoke=passed', 'tekitLiveProfileRestart=passed', 'tekitVpnOwners=passed', 'tekitVpnTraffic=passed',
            'tekitCompanionSessionLifetime=passed', 'tekitCompanionRestartPrepared=passed',
            'tekitMainUserVpnConsent=passed', 'tekitMainUserVpnPolicyRetained=passed']
        : ['tekitProfileAvailabilitySmoke=passed', 'tekitPrimaryPointer=passed', 'tekitSaveDuringSync=passed',
            'tekitHomeGesture=passed', 'tekitLiveAccessibilityBinding=passed', 'tekitSingleHandoffQuery=passed',
            'tekitRevokeDuringSync=passed', 'tekitCompanionReleasePending=passed'];
    requireInstrumentationReports(output, 'Cross-profile smoke', [
        ...required, 'tekitStatusReader=passed', 'tekitVpnPointer=passed', 'tekitLivePreferenceSync=passed',
        'tekitConnectCompanion=passed', 'tekitDockForwarding=passed', 'tekitCompanionInstallRecord=passed',
        ...(hostInstall ? ['tekitHostPreferences=passed', 'tekitHostCompanionInstall=passed'] : []),
    ]);
}

function profileInstallInstrumentationArguments(profileUser, systemInstaller, hostInstall = false) {
    return [
        'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r', '-e', 'managedProfileUser', profileUser,
        '-e', 'profileInstallSmoke', systemInstaller ? 'confirmed' : 'true',
        ...(systemInstaller ? ['-e', 'systemInstaller', systemInstaller] : []),
        ...(hostInstall ? ['-e', 'installCompanion', 'false', '-e', 'unreadablePrimary', 'stage'] : []),
        '-e', 'class', 'app.tekit.primary.apps.ProfileInstallInstrumentedTest',
        appInstrumentationRunner,
    ];
}

async function prepareProfileSystemInstaller(requireAdb, profileUser, { systemInstaller, restoreInstaller }) {
    if (restoreInstaller) {
        await requireAdb(['shell', 'pm', 'install-existing', '--user', profileUser, systemInstaller], installTimeout);
    }
    const systemPackages = await requireAdb(['shell', 'pm', 'list', 'packages', '-s', '-e', '--user', profileUser]);
    if (!adbLines(systemPackages).includes(`package:${systemInstaller}`)) {
        throw new Error(`Expected enabled system installer ${systemInstaller} for work profile user ${profileUser}`);
    }
    return systemInstaller;
}

function requireProfileInstallInstrumentationSuccess(output, confirmedInstall, hostInstall = false) {
    requireInstrumentationReports(output, 'Profile install', confirmedInstall
        ? ['tekitProfileInstall=confirmedByUser', 'tekitProfileUninstall=passed', 'tekitInstallRecreation=passed']
        : ['tekitProfileInstall=blockedByPolicy', 'tekitOfflineUi=passed', 'tekitFilesDock=passed',
            'tekitFloatingDock=passed', 'tekitOutsideActions=passed',
            ...(hostInstall ? ['tekitCompanionOptOut=passed', 'tekitUnreadablePrimary=staged'] : [])]);
}

function requireProfileDeletionRequest(output, profileUser) {
    const lines = adbLines(output);
    const install = 'INSTRUMENTATION_STATUS: tekitProfileInstall=installedThroughDaemon';
    const prefix = 'INSTRUMENTATION_STATUS: tekitManagedProfileDelete=';
    const requests = lines.filter(line => line.startsWith(prefix));
    const request = requests.length === 1 &&
        /^user=([1-9]\d{0,4}) daemonPid=([1-9]\d*)$/.exec(requests[0].slice(prefix.length));
    if (!request || request[1] !== profileUser || !lines.includes(install)) {
        throw new Error(`Expected online installation and a deletion request for work profile user ${profileUser}`);
    }

    // Android can report process death even when the delete succeeded. The caller verifies the
    // operation in Daemon's log and the resulting device state after its process exits.
    const processDied = lines.includes('INSTRUMENTATION_RESULT: shortMsg=Process crashed.') &&
        lines.includes('INSTRUMENTATION_CODE: 0') &&
        !lines.some(line => /^INSTRUMENTATION_(?:FAILED|ABORTED):|^INSTRUMENTATION_STATUS_CODE: -/.test(line));
    if (!processDied) {
        requireInstrumentationReports(output, 'Profile install and delete', [
            'tekitManagedProfileDeleteResult=deleted',
        ]);
    }
    return request[2];
}

async function runProfileInstallAndDeletionSmoke(adb, profileUser, testTimeout) {
    const requireAdb = checkedAdb(adb);
    const base = await installedPrimaryPath(requireAdb, profileUser);
    const readPointer = () => requireAdb(['shell', 'settings', 'get', 'global', managedProfilePointer]);
    if (await readPointer() !== profileUser) {
        throw new Error(`Expected ${managedProfilePointer} to select the test profile user ${profileUser}`);
    }
    requireNoMainUserTestPackages(await requireAdb(['shell', 'pm', 'list', 'packages', '--user', '0']));
    const daemon = requireAdb([
        'shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${base}`,
        '/system/bin/app_process', '/system/bin', 'app.tekit.daemon.DaemonMain', 'daemon', profileUser,
    ], testTimeout + adbTimeout);
    const install = requireAdb([
        'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r', '-e', 'managedProfileUser', profileUser,
        '-e', 'profileInstallSmoke', 'online', '-e', 'class', 'app.tekit.primary.apps.ProfileInstallInstrumentedTest',
        appInstrumentationRunner,
    ], testTimeout).then(output => {
        console.log(output);
        return requireProfileDeletionRequest(output, profileUser);
    });
    const [, daemonPid] = await Promise.all([daemon, install]);
    const confirmation = new RegExp(
        `^I/${managedProfileDeletionTag}\\(\\s*${daemonPid}\\): confirmed that managed profile ${profileUser} is absent$`,
    );
    const logs = await requireAdb(['shell', 'logcat', '-d', '-v', 'brief', '-s', `${managedProfileDeletionTag}:I`]);
    if (!adbLines(logs).some(line => confirmation.test(line))) {
        throw new Error(`Daemon PID ${daemonPid} did not confirm deletion of work profile user ${profileUser}\n${logs}`);
    }
    requireOnlyMainUser(await requireAdb(listUsers));
    if (await readPointer() !== 'null') {
        throw new Error(`Daemon did not clear ${managedProfilePointer} after deleting work profile user ${profileUser}`);
    }
    console.log(`Daemon PID ${daemonPid} confirmed deletion of work profile user ${profileUser}, cleared the pointer and exited`);
}

function requireNoMainUserTestPackages(output, additionalPackages = []) {
    const packages = new Set(adbLines(output.trim()));
    if (!packages.has('package:android')) throw new Error(`Could not read the Main User package list\n${output}`);
    for (const name of ['app.tekit', profileInstallFixturePackage, ...additionalPackages]) {
        if (packages.has(`package:${name}`)) throw new Error(`${name} is installed for Main User`);
    }
    return packages;
}

async function requireHostInstallPreflight(requireAdb) {
    if (await requireAdb(['shell', 'id', '-u']) !== '2000') {
        throw new Error('Host installer smoke requires the ADB shell UID (2000)');
    }
    if (await requireAdb(['shell', 'getprop', 'ro.kernel.qemu']) !== '1') {
        throw new Error('Host installer smoke requires an emulator');
    }
    const packages = requireNoMainUserTestPackages(await requireAdb(listMainUserPackageInventory));
    if (packages.has('package:com.sprd.engineermode')) {
        throw new Error('Host installer smoke requires an image without com.sprd.engineermode');
    }
    return packages;
}

function requireHostInstallPointerRejection({ code, stdout, stderr }) {
    const failure = adbLines(stderr);
    const lines = [...adbLines(stdout), ...failure];
    if (code === 0 || lines.some((line) => isPrimaryReceiptLine(line) ||
        line.startsWith('installer: Primary deployed on '))) {
        throw new Error('Host installer reported Primary readiness or deployment with a malformed work profile pointer');
    }
    const helperOutput = failure.indexOf('installer: helper output:');
    const detail = failure.slice(0, helperOutput);
    const reason = `Invalid ${managedProfilePointer} deployment pointer`;
    if (code !== 1 || helperOutput === -1 || !detail.includes('installer: failed at bootstrap') ||
        !detail.includes('the bootstrap helper failed (exit 1). Helper output:') ||
        !detail.includes(`tekit-adb: bootstrap failed: ${reason}`)) {
        throw new Error(`Expected Bootstrap to reject the malformed work profile pointer: ${reason}`);
    }
}

function requireHostInstallSuccess({ code, stdout }, serial) {
    if (code !== 0) throw new Error(`Host installer exited with ${code}`);
    const lines = adbLines(stdout);
    const deployments = lines.filter((line) => line.startsWith('installer: Primary deployed on '));
    if (deployments.length !== 1 || deployments[0] !== `installer: Primary deployed on ${serial}`) {
        throw new Error(`Host installer did not report verified Primary deployment on ${serial}`);
    }
    const profiles = lines.filter((line) => line.startsWith('  managed profile user '));
    const user = profiles.length === 1 && /^  managed profile user ([1-9]\d{0,4})$/.exec(profiles[0]);
    if (!user) throw new Error('Host installer did not report a valid managed profile user');
    const versions = lines.filter((line) => line.startsWith('  app.tekit '));
    const version = versions.length === 1 && /^  app\.tekit (\d+\.\d+\.\d+) \(versionCode 110\)$/.exec(versions[0]);
    if (!version) throw new Error('Host installer did not report the Primary product version and fixed Android code');
    if (!lines.includes('  daemon assistance failed; daemon session status unknown')) {
        throw new Error('Host installer did not report the expected optional Daemon assistance failure');
    }
    return { profileUser: user[1], productVersion: version[1] };
}

async function installedPrimaryPath(requireAdb, profileUser) {
    const output = await requireAdb(['shell', 'pm', 'path', '--user', profileUser, 'app.tekit']);
    const match = /^package:(\/data\/app\/app\.tekit-[A-Za-z0-9_-]+={0,2}\/base\.apk)$/.exec(output);
    if (!match) throw new Error(`Expected one installed Primary base APK for work profile user ${profileUser}\n${output}`);
    return match[1];
}

async function checkPrimaryHandshake(requireAdb, { profileUser, productVersion }, { bothUsers = false } = {}) {
    const base = await installedPrimaryPath(requireAdb, profileUser);
    const identity = `user=${profileUser} productVersion=${productVersion}`;
    const verifyHandshake = async () => {
        const output = await requireAdb([
            'shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${base}`,
            '/system/bin/app_process', '/system/bin', 'app.tekit.daemon.BridgeVersionSmokeMain', profileUser,
            ...(bothUsers ? ['--both-users'] : []),
        ], 45_000);
        const markers = adbLines(output).filter(line => line.startsWith('TEKIT_BRIDGE_'));
        const steps = bothUsers ? ['TARGET', 'VERSION', 'HANDSHAKE', 'USERS'] : ['TARGET', 'VERSION', 'INSTALL', 'HANDSHAKE'];
        const expected = steps.map(step => `TEKIT_BRIDGE_${step}_OK ${identity}`);
        if (markers.length !== expected.length || expected.some((line, index) => markers[index] !== line)) {
            throw new Error(`Expected ordered bridge results:\n${expected.join('\n')}\nReceived:\n${output}`);
        }
        console.log(markers.join('\n'));
    };
    if (bothUsers) return verifyHandshake();

    const observe = async (phase) => {
        const output = await requireAdb([
            'shell', '/system/bin/env', `CLASSPATH=${base}`, '/system/bin/app_process', '/system/bin',
            'app.tekit.adb.PrimaryDaemonObservationSmokeMain', profileUser, phase,
        ], 45_000);
        const prefix = 'TEKIT_DAEMON_OBSERVATION_';
        const expected = `${prefix}${phase}_OK ${identity}`;
        const markers = adbLines(output).filter(line => line.startsWith(prefix));
        if (markers.length !== 1 || markers[0] !== expected) {
            throw new Error(`Expected ${expected}\nReceived:\n${output}`);
        }
        console.log(markers[0]);
    };
    requireNoMainUserTestPackages(await requireAdb(['shell', 'pm', 'list', 'packages', '--user', '0']),
        ['app.tekit.test']);
    await observe('OFFLINE');
    const [handshake, ready] = await Promise.allSettled([verifyHandshake(), observe('READY')]);
    if (handshake.status === 'rejected') throw handshake.reason;
    if (ready.status === 'rejected') throw ready.reason;
    await observe('WITHDRAWN');
    const installed = await requireAdb(['shell', 'pm', 'path', '--user', '0', 'app.tekit']);
    if (installed !== `package:${base}`) {
        throw new Error(`Expected Companion to share Primary's installed APK after setup\n${installed}`);
    }
}

async function runHostInstall(requireAdb, target, testTimeout, { serial, userdataDirectory, signal, env }, installCompanion) {
    const initialPackages = await requireHostInstallPreflight(requireAdb);
    const config = path.join(userdataDirectory, 'installer.json');
    writeFileSync(config, JSON.stringify({
        apk: target, serial, installCompanion, appConfig: { autoActivation: false },
    }), 'utf8');
    const installer = path.join(__dirname, '../../boot/installer/index.js');
    // Keep even unbound ADB diagnostics on the reserved emulator before the CLI selects its device.
    const invokeInstaller = () => command(process.execPath, [installer, '--config', config], testTimeout,
        signal, { ...env, ANDROID_SERIAL: serial });
    const readPointer = async () => adbLines(await requireAdb(['shell', 'settings', 'list', 'global']))
        .find((line) => line.startsWith(`${managedProfilePointer}=`));
    if (await readPointer() !== undefined) {
        throw new Error(`Expected no ${managedProfilePointer} before host installer smoke`);
    }
    const writePointer = value => requireAdb(['shell', 'settings', 'put', 'global', managedProfilePointer, value]);
    await writePointer(invalidProfilePointer);
    const rejected = await invokeInstaller();
    try {
        requireHostInstallPointerRejection(rejected);
    } catch (error) {
        process.stdout.write(rejected.stdout);
        process.stderr.write(rejected.stderr);
        throw error;
    }
    if (await readPointer() !== `${managedProfilePointer}=${invalidProfilePointer}`) {
        throw new Error(`Host installer changed the malformed ${managedProfilePointer}`);
    }
    requireOnlyMainUser(await requireAdb(listUsers));
    const packages = requireNoMainUserTestPackages(await requireAdb(listMainUserPackageInventory));
    const added = [...packages].filter((name) => !initialPackages.has(name));
    if (added.length) throw new Error(`Host installer added packages after pointer rejection: ${added.join(', ')}`);
    console.log('Host installer rejected a malformed work profile pointer and preserved the pointer and inventory');

    await writePointer(nonexistentProfileUser);
    if (await readPointer() !== `${managedProfilePointer}=${nonexistentProfileUser}`) {
        throw new Error(`Could not set a work profile pointer to absent user ${nonexistentProfileUser}`);
    }
    const result = await invokeInstaller();
    process.stdout.write(result.stdout);
    process.stderr.write(result.stderr);
    const deployed = requireHostInstallSuccess(result, serial);
    if (deployed.profileUser === nonexistentProfileUser ||
            await readPointer() !== `${managedProfilePointer}=${deployed.profileUser}`) {
        throw new Error(`Host installer did not replace the stale ${managedProfilePointer} with user ${deployed.profileUser}`);
    }
    console.log(`Host installer replaced the pointer to absent user ${nonexistentProfileUser} with work profile user ${deployed.profileUser}`);
    return deployed;
}

function checkedAdb(adb) {
    return async (args, deadline) => {
        const result = await adb(args, deadline);
        if (result.code !== 0) throw new Error(`${args.join(' ')} failed\n${result.stdout}${result.stderr}`);
        return result.stdout.trim();
    };
}

async function runCrossProfileSmoke(adb, profileUser, { vpnSmoke, hostInstall, testTimeout }) {
    const instrument = async (scenario, companionRestart) => {
        const result = await adb(crossProfileInstrumentationArguments(profileUser, vpnSmoke, hostInstall, companionRestart),
            testTimeout);
        process.stdout.write(result.stdout);
        process.stderr.write(result.stderr);
        if (result.code !== 0) throw new Error(`${scenario} instrumentation exited with ${result.code}`);
        return result.stdout;
    };
    const requireAdb = checkedAdb(adb);
    const runPrimary = async (testClass, flag, reports) => {
        const output = await requireAdb([
            'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r',
            '-e', 'managedProfileUser', profileUser, '-e', flag, 'true',
            '-e', 'class', `app.tekit.sharing.${testClass}`, appInstrumentationRunner,
        ], testTimeout);
        console.log(output);
        requireInstrumentationReports(output, flag, reports);
    };
    if (hostInstall && vpnSmoke) {
        await runPrimary('SetupConnectionInstrumentedTest', 'hostCompanionPending', ['tekitHostCompanionPending=passed']);
    }
    const test = await instrument('Status sharing');
    requireCrossProfileInstrumentationSuccess(test, vpnSmoke, hostInstall);
    await requireAdb(['shell', 'am', 'force-stop', '--user', '0', 'app.tekit'], adbTimeout);
    if (!vpnSmoke) {
        await runPrimary('SetupConnectionInstrumentedTest', 'setupConnectionSmoke', [
            'tekitSetupConnection=passed', 'tekitDockSessionLoss=passed',
        ]);
        await runPrimary('DockHomeInstrumentedTest', 'dockHomeSmoke', ['tekitDockHomeRemoval=passed']);
        await runPrimary('DockHomeInstrumentedTest', 'dockHomeRestart', ['tekitDockHomeRestart=passed']);
        await runPrimary('SetupConnectionInstrumentedTest', 'prepareFirstSetupSmoke', ['tekitFirstSetupPending=passed']);
        await runPrimary('SetupConnectionInstrumentedTest', 'firstSetupConnectionSmoke', ['tekitFirstSetupConnection=passed']);
        return;
    }

    const requestPrimary = async (action, timeout = adbTimeout) => {
        const output = await requireAdb([
            'shell', 'am', 'broadcast', '--user', profileUser, '-a', `app.tekit.test.${action}_VPN_SMOKE`,
            '-n', 'app.tekit/.sharing.testfixture.VpnPolicySmokeReceiver',
        ], timeout);
        const lines = adbLines(output).filter((line) => line.startsWith('Broadcast completed:'));
        const reply = lines.length === 1 && /^Broadcast completed: result=-1(?:, data="([^"]+)")?$/.exec(lines[0]);
        if (!reply || (action === 'READ') !== (reply[1] !== undefined)) {
            throw new Error(`Primary VPN ${action} did not return a successful ordered result\n${output}`);
        }
        return reply[1];
    };
    const awaitPrimaryVpnState = async (expected) => {
        const deadline = performance.now() + Math.min(testTimeout, vpnSettleTimeout);
        let actual;
        do {
            const remaining = Math.max(1, Math.ceil(deadline - performance.now()));
            actual = await requestPrimary('READ', Math.min(adbTimeout, remaining));
            if (actual === expected) return;
            const wait = Math.min(vpnPollInterval, deadline - performance.now());
            if (wait <= 0) break;
            await delay(wait);
        } while (performance.now() < deadline);
        throw new Error(`Expected Primary VPN ${expected}. Received ${actual}`);
    };

    await awaitPrimaryVpnState('wanted=true readiness=READY service=Running connected=false');
    await requestPrimary('DISABLE');
    await awaitPrimaryVpnState('wanted=false readiness=INACTIVE service=Stopped connected=false');
    const restarted = await instrument('Companion restart', true);
    requireInstrumentationReports(restarted, 'Companion restart', ['tekitCompanionRestart=passed']);
}

async function runDaemonCompanionLifecycleSmoke(adb, profileUser, testTimeout) {
    const requireAdb = checkedAdb(adb);
    const base = await installedPrimaryPath(requireAdb, profileUser);
    const mainBase = await requireAdb(['shell', 'pm', 'path', '--user', '0', 'app.tekit']);
    if (mainBase !== `package:${base}`) {
        throw new Error('Expected the installed Companion to share the test profile Primary APK');
    }

    const daemon = requireAdb([
        'shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${base}`,
        '/system/bin/app_process', '/system/bin', 'app.tekit.daemon.DaemonMain', 'daemon', profileUser,
    ], 2 * testTimeout + adbTimeout);
    const runPhase = async (user, flag, test, report) => {
        const output = await requireAdb([
            'shell', 'am', 'instrument', '--user', user, '-w', '-r',
            '-e', 'managedProfileUser', profileUser, '-e', flag, 'true',
            '-e', 'class', `app.tekit.sharing.${test}`, appInstrumentationRunner,
        ], testTimeout);
        console.log(output);
        requireInstrumentationReports(output, flag, [report]);
    };
    const phases = async () => {
        await runPhase('0', 'daemonVpnRecovery',
            'CrossProfileStatusSharingInstrumentedTest#daemonRecoversOwnerlessMainUserVpnPolicy',
            'tekitDaemonVpnRecovery=passed');
        await runPhase(profileUser, 'realCompanionRemoval',
            'SetupConnectionInstrumentedTest#removesCompanionThroughTheReadyDaemon',
            'tekitRealCompanionRemoval=passed');
    };
    await Promise.all([daemon, phases().catch(async error => {
        try {
            const diagnostics = await requireAdb([
                'shell', 'logcat', '-d', '-v', 'brief', '-s', 'tekit-daemon:I', 'tekit-daemon-bridge:D',
                'tekit-daemon-companion-remove:I', 'PrimaryCompanionSetup:W',
            ]);
            console.error(diagnostics);
        } catch (diagnosticError) {
            console.error(`Could not read Companion lifecycle diagnostics: ${diagnosticError.message}`);
        }
        throw error;
    })]);
    requireNoMainUserTestPackages(await requireAdb(['shell', 'pm', 'list', 'packages', '--user', '0']));
    if (await installedPrimaryPath(requireAdb, profileUser) !== base ||
            await requireAdb(['shell', 'settings', 'get', 'global', managedProfilePointer]) !== profileUser) {
        throw new Error('Companion removal changed the Primary APK or work profile pointer');
    }
}

async function runManagedProfileSmoke(adb, target, testApk, {
    testTimeout, existingApk, lockedPreflight, vpnSmoke, installFixture, confirmedInstall, systemInstaller,
    restoreInstaller, hostInstall, expectedVersion,
}, installerContext) {
    const requireAdb = checkedAdb(adb);
    const runFixture = async (label, ...args) => {
        const result = await adb([
            'shell', 'env', `CLASSPATH=${managedProfileFixture}`, '/system/bin/app_process', '/system/bin',
            managedProfileEntry, managedProfileFixture, ...args,
        ], testTimeout);
        process.stdout.write(result.stdout);
        process.stderr.write(result.stderr);
        if (result.code !== 0) throw new Error(`${label} exited with ${result.code}`);
        return result;
    };
    requireOnlyMainUser(await requireAdb(listUsers));
    let targetSha256;
    if (!hostInstall) {
        targetSha256 = await apkSha256(target);
        if (existingApk) {
            requireNoMainUserTestPackages(await requireAdb(listMainUserPackageInventory),
                ['app.tekit.test', 'app.tekit.daemon.test']);
            const output = await requireAdb(['install', '--user', '0', target], installTimeout);
            if (!/^Success\s*$/m.test(output)) throw new Error(`Could not install the target APK for Main User\n${output}`);
        }
        await requireAdb(['push', target, managedProfileFixture], installTimeout);
        if (lockedPreflight) {
            await requireAdb(['shell', 'locksettings', 'set-disabled', 'false']);
            await requireAdb(['shell', 'input', 'keyevent', 'KEYCODE_SLEEP']);
            const result = await runFixture('Managed profile locked preflight', '--locked-preflight');
            requireDeploymentRejection(result, 'MANAGED_PROFILE_LOCKED_OK user=0');
            requireOnlyMainUser(await requireAdb(listUsers));
        }
    }
    await requireAdb(['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP']);
    await requireAdb(['shell', 'input', 'keyevent', 'KEYCODE_MENU']);
    const statusSharing = Boolean(testApk && !installFixture);
    let profileUser;
    let deployment;
    if (hostInstall) {
        deployment = await runHostInstall(requireAdb, target, testTimeout, installerContext, !installFixture);
        profileUser = deployment.profileUser;
        if (vpnSmoke) await checkPrimaryHandshake(requireAdb, deployment);
    } else {
        const scenario = existingApk ? ['--existing-apk'] : statusSharing ? ['--status-sharing'] : [];
        const result = await runFixture('Managed profile test', ...scenario);
        profileUser = requireManagedProfileSuccess(result.stdout, targetSha256, {
            verifyRelaunch: !existingApk && !statusSharing,
            expectedVersion,
            existingApk,
        });
    }
    if (!testApk) return profileUser;

    if (installFixture) {
        const installer = confirmedInstall
            ? await prepareProfileSystemInstaller(requireAdb, profileUser, { systemInstaller, restoreInstaller })
            : undefined;
        const testInstall = await requireAdb(['install', '--user', profileUser, '-t', testApk], installTimeout);
        if (!/^Success\s*$/m.test(testInstall)) throw new Error(`Could not install the profile test APK\n${testInstall}`);
        await requireAdb(['push', installFixture, profileInstallFixture], installTimeout);
        const test = await adb(profileInstallInstrumentationArguments(profileUser, installer, hostInstall), testTimeout);
        process.stdout.write(test.stdout);
        process.stderr.write(test.stderr);
        if (test.code !== 0) throw new Error(`Profile install instrumentation exited with ${test.code}`);
        requireProfileInstallInstrumentationSuccess(test.stdout, confirmedInstall, hostInstall);
        if (hostInstall) {
            await requireAdb(['push', target, managedProfileFixture], installTimeout);
            await requireAdb(['shell', 'am', 'force-stop', '--user', profileUser, 'app.tekit']);
            const rejected = await runFixture('Unreadable Primary record', '--unreadable-state');
            requireDeploymentRejection(rejected, `MANAGED_PROFILE_PREPARATION_FAILED_OK user=${profileUser}`);
            const checkRecord = async (mode, reports) => {
                const output = await requireAdb([
                    'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r',
                    '-e', 'managedProfileUser', profileUser, '-e', 'unreadablePrimary', mode,
                    ...(mode === 'verify' ? ['-e', 'stageTransientRead', 'true'] : []),
                    '-e', 'class', 'app.tekit.primary.bootstrap.UnreadablePrimaryInstrumentedTest',
                    appInstrumentationRunner,
                ], testTimeout);
                console.log(output);
                requireInstrumentationReports(output, 'Primary record', reports);
            };
            await checkRecord('verify', ['tekitUnreadablePrimary=preserved', 'tekitTransientRead=staged']);
            await checkRecord('retry', ['tekitTransientRead=recovered', 'tekitStartupReceipt=replaced']);
            await runProfileInstallAndDeletionSmoke(adb, profileUser, testTimeout);
        }
        if (confirmedInstall) {
            const profilePackages = await requireAdb(['shell', 'pm', 'list', 'packages', '--user', profileUser]);
            if (!adbLines(profilePackages).includes(`package:${profileInstallFixturePackage}`)) {
                throw new Error(`${profileInstallFixturePackage} is missing for work profile user ${profileUser}`);
            }
        }
        requireNoMainUserTestPackages(await requireAdb(['shell', 'pm', 'list', 'packages', '--user', '0']));
        return;
    }

    if (!(deployment && vpnSmoke)) {
        await requireAdb(['shell', 'pm', 'install-existing', '--user', '0', 'app.tekit'], installTimeout);
    }
    const testInstall = await requireAdb(['install', '--user', '0', '-t', testApk], installTimeout);
    if (!/^Success\s*$/m.test(testInstall)) throw new Error(`Could not install the status sharing test APK\n${testInstall}`);
    // The Managed Profile runs the Settings handoff test or the VPN traffic receiver.
    await requireAdb(['shell', 'pm', 'install-existing', '--user', profileUser, 'app.tekit.test'], installTimeout);

    await runCrossProfileSmoke(adb, profileUser, { vpnSmoke, hostInstall, testTimeout });
    if (deployment && vpnSmoke) {
        await checkPrimaryHandshake(requireAdb, deployment, { bothUsers: true });
        await runDaemonCompanionLifecycleSmoke(adb, profileUser, testTimeout);
    }
}

async function runPrimaryUpdateSmoke(adb, target, testApk, {
    testTimeout, updateApk, daemonTestApk, updateProductVersion, updateSha256, realUpdate,
}, runUpdateLockSmoke) {
    const requireAdb = checkedAdb(adb);
    const profileUser = await runManagedProfileSmoke(adb, target, undefined, {
        testTimeout, expectedVersion: primaryUpdateBaseline,
    });
    const requireMainUserIsolation = async () => requireNoMainUserTestPackages(
        await requireAdb(['shell', 'pm', 'list', 'packages', '--user', '0']), ['app.tekit.test', 'app.tekit.daemon.test']);
    await requireMainUserIsolation();

    const testInstall = await requireAdb(['install', '--user', profileUser, '-t', testApk], installTimeout);
    if (!/^Success\s*$/m.test(testInstall)) throw new Error(`Could not install the Primary update test APK\n${testInstall}`);
    await requireAdb(['push', updateApk, primaryUpdateFixture], installTimeout);
    const instrument = async (phase, previousPid) => {
        const result = await adb([
            'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r',
            '-e', 'managedProfileUser', profileUser, '-e', 'primaryUpdate', phase,
            '-e', 'updateSha256', updateSha256, '-e', 'updateProductVersion', updateProductVersion,
            ...(previousPid ? ['-e', 'previousDaemonPid', previousPid] : []),
            '-e', 'class', 'app.tekit.primary.update.PrimaryUpdateInstrumentedTest', appInstrumentationRunner,
        ], testTimeout);
        process.stdout.write(result.stdout);
        process.stderr.write(result.stderr);
        return result;
    };
    const installedBasePath = () => installedPrimaryPath(requireAdb, profileUser);
    if (realUpdate) {
        await runRealPrimaryUpdateSmoke(adb, {
            profileUser, testTimeout, installedBasePath, instrument, requireInstrumentationReports,
        });
        await requireMainUserIsolation();
        return;
    }
    const requirePhase = async (phase, report) => {
        const { code, stdout } = await instrument(phase);
        if (code !== 0) throw new Error(`Primary update ${phase} instrumentation exited with ${code}`);
        requireInstrumentationReports(stdout, `Primary update ${phase}`, [`tekitPrimaryUpdate=${report}`]);
    };

    await requirePhase('stage', 'staged');
    const beforePath = await installedBasePath();
    await runUpdateLockSmoke(adb, daemonTestApk, beforePath, async () => {
        const output = await requireAdb(['install', '-r', '--user', profileUser, '-t', updateApk], installTimeout);
        if (!/^Success\s*$/m.test(output)) throw new Error(`Could not replace the Primary APK\n${output}`);
        return installedBasePath();
    }, updateProductVersion);
    await requirePhase('verify', 'verified');
    await requireMainUserIsolation();
}

async function run(options, controller) {
    const sdk = options.sdk ?? process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT ?? localSdk();
    if (!sdk) throw new Error('Set --sdk, ANDROID_HOME, ANDROID_SDK_ROOT or local.properties sdk.dir');
    const exe = windows ? '.exe' : '';
    const adbFile = requireFile(path.join(sdk, 'platform-tools', `adb${exe}`));
    const emulatorFile = requireFile(path.join(sdk, 'emulator', `emulator${exe}`));
    const target = options.targetApk && requireFile(options.targetApk);
    const testApk = options.testApk && requireFile(options.testApk);
    const updateApk = options.updateApk && requireFile(options.updateApk);
    const daemonTestApk = options.daemonTestApk && requireFile(options.daemonTestApk);
    const installApk = options.confirmedInstallApk ?? options.blockedInstallApk;
    const installFixture = installApk && requireFile(installApk);
    const confirmedInstall = Boolean(options.confirmedInstallApk);
    const env = { ...process.env, ANDROID_HOME: path.resolve(sdk), ANDROID_SDK_ROOT: path.resolve(sdk) };
    delete env.ADB_SERVER_SOCKET;
    delete env.ANDROID_ADB_SERVER_ADDRESS;
    env.ANDROID_ADB_SERVER_PORT = '5037';

    const reservation = await reservePorts();
    const serial = `emulator-${reservation.port}`;
    const adb = (args, timeout = adbTimeout) =>
        command(adbFile, ['-H', loopback, '-P', '5037', '-s', serial, ...args],
            timeout, controller.signal, env);
    let report;
    let emulator;
    let userdataDirectory;
    let error;
    let outcome;
    try {
        const check = await adb(['get-state']);
        if (check.code === 0 || !/device .*not found/i.test(check.stderr)) {
            throw new Error(`Cannot reserve ${serial}: ${(check.stderr || check.stdout).trim()}`);
        }
        report = await consoleReport(reservation.port);
        if (options.api === '28') {
            const temporary = path.join(__dirname, '../../develop/tmp');
            mkdirSync(temporary, { recursive: true });
            userdataDirectory = mkdtempSync(path.join(temporary, 'emulator-userdata-'));
        }
        const userdataImage = userdataDirectory && path.join(userdataDirectory, 'userdata-qemu.img');
        if ((options.managedProfileSmoke || options.daemonLockSmoke) && (!userdataImage || existsSync(userdataImage))) {
            throw new Error('This smoke test requires a fresh temporary userdata image');
        }
        const update = updateApk && await pinPrimaryUpdateApks(target, updateApk, userdataDirectory);
        controller.signal.throwIfAborted();
        reservation.release();
        emulator = launchEmulator(emulatorFile,
            emulatorArguments(options.avd, reservation.port, report.port, userdataImage), controller, env);
        console.log(`Starting ${options.avd} on ${serial}`);
        const image = await waitForBoot(adb, report, options, controller.signal);
        if (image) {
            console.log(`Android image on ${serial} (API ${options.api}, ABI ${image.abi}, fingerprint ${image.fingerprint})`);
        }
        if (options.daemonLockSmoke) {
            if (image?.abi !== 'x86_64') throw new Error('Daemon lock smoke requires x86_64');
            const { runDaemonLockSmoke } = require('./daemon-lock');
            await runDaemonLockSmoke(adb, testApk);
            outcome = `Daemon setup dispatch with simulated device state and lock handoff passed on ${serial} (UID 1000)`;
        } else if (update) {
            if (image?.abi !== 'x86_64') throw new Error('Primary update smoke requires x86_64');
            const { runUpdateLockSmoke } = require('./daemon-lock');
            await runPrimaryUpdateSmoke(adb, update.target, testApk, { ...options, ...update, daemonTestApk },
                runUpdateLockSmoke);
            const updateMode = options.realUpdate ? 'real installation and Daemon replacement' : 'package replacement and lock handoff';
            outcome = `Managed profile Primary update to ${options.updateProductVersion} with ${updateMode} passed on ${serial}`;
        } else if (options.managedProfileSmoke) {
            if (options.hostInstall && image.abi !== 'x86_64') {
                throw new Error('Host installer smoke requires x86_64');
            }
            await runManagedProfileSmoke(adb, target, testApk, { ...options, installFixture, confirmedInstall },
                { serial, userdataDirectory, signal: controller.signal, env });
            let checks = '';
            if (confirmedInstall) checks = ' and install confirmation';
            else if (installFixture) checks = ', install policy rejection, offline Apps and Dock, and Outside Apps actions';
            else if (options.vpnSmoke) checks = ', status sharing and VPN';
            else if (testApk) checks = ' and status sharing';
            else if (options.lockedPreflight) checks = ' and locked deployment rejection';
            else if (options.existingApk) checks = ' deployment with an existing Main User APK';
            const deployment = options.hostInstall ? 'Host installer and managed profile' : 'Managed profile';
            if (options.hostInstall && installFixture) checks += ', Daemon-assisted profile installation and deletion';
            if (options.hostInstall && options.vpnSmoke) checks += ', Daemon VPN policy recovery and Companion removal';
            outcome = `${deployment}${checks} smoke passed on ${serial}`;
        } else if (testApk) {
            for (const [apk, flags] of [[target, []], [testApk, ['-t']]]) {
                if (!apk) continue;
                const result = await adb(['install', '-r', ...flags, apk], installTimeout);
                if (result.code !== 0 || !/^Success\s*$/m.test(result.stdout)) {
                    throw new Error(`Install failed for ${apk}\n${result.stdout}${result.stderr}`);
                }
            }
            const result = await adb(['shell', 'am', 'instrument', '-w', '-r', options.runner],
                options.testTimeout);
            process.stdout.write(result.stdout);
            process.stderr.write(result.stderr);
            if (result.code !== 0) throw new Error(`Instrumentation command exited with ${result.code}`);
            const count = standaloneInstrumentationCount(result.stdout, options.runner);
            outcome = `Instrumentation passed on ${serial} (${count} passing test(s))`;
        } else {
            outcome = `Smoke passed on ${serial} (API ${options.api})`;
        }
        controller.signal.throwIfAborted();
    } catch (failure) {
        error = failure;
    } finally {
        if (!emulator) reservation.release();
        report?.close();
        try {
            if (emulator) await stopEmulator(emulator.child);
            if (userdataDirectory) {
                rmSync(userdataDirectory, { recursive: true, force: true, maxRetries: 4 });
            }
        } catch (failure) {
            error = error ? new Error(`${error.message}\n${failure.message}`) : failure;
        }
    }
    if (error) {
        const logs = emulator?.logs();
        throw new Error(logs ? `${error.message}\nEmulator output:\n${logs}` : error.message);
    }
    console.log(outcome);
}

async function main() {
    const controller = new AbortController();
    const interrupt = () => controller.abort(new Error('Interrupted'));
    process.on('SIGINT', interrupt);
    process.on('SIGTERM', interrupt);
    try {
        const options = parseOptions(process.argv.slice(2));
        if (options.help) console.log(usage);
        else await run(options, controller);
    } catch (error) {
        process.exitCode = 1;
        console.error(`emulator: ${error.message}`);
    } finally {
        process.off('SIGINT', interrupt);
        process.off('SIGTERM', interrupt);
    }
}

module.exports = {
    adbLines, crossProfileInstrumentationArguments, emulatorArguments, instrumentationCount, parseOptions,
    pinPrimaryUpdateApks, runCrossProfileSmoke, runManagedProfileSmoke, runPrimaryUpdateSmoke, runProfileInstallAndDeletionSmoke,
    runDaemonCompanionLifecycleSmoke,
    prepareProfileSystemInstaller, profileInstallInstrumentationArguments, requireProfileInstallInstrumentationSuccess,
    requireCrossProfileInstrumentationSuccess, requireHostInstallPointerRejection, requireHostInstallPreflight,
    requireHostInstallSuccess, checkPrimaryHandshake, requireDeploymentRejection, requireManagedProfileSuccess,
    requireNoMainUserTestPackages, requireOnlyMainUser, standaloneInstrumentationCount, waitForBoot,
};

if (require.main === module) void main();
