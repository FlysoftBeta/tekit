'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { normalizeConfig } = require('../config');
const {
    BOOTSTRAP_CLASS,
    PHASE_NAMES,
    REMOTE_APP_CONFIG,
    REMOTE_APK,
    InstallerError,
    bootstrapArgs,
    formatFailureReport,
    runInstaller,
} = require('../pipeline');

const TIMEOUTS = {
    deviceSec: 1,
    unlockSec: 1,
    pushSec: 1,
    bootstrapSec: 1,
    daemonSec: 1,
};

const PROPS = {
    'ro.product.model': 'Pixel',
    'ro.build.version.release': '14',
    'ro.build.version.sdk': '34',
    'ro.product.cpu.abi': 'arm64-v8a',
};

const LOGCAT = [
    '01-01 00:00:01.000  100  200 I ActivityManager: Start proc 4242:tekit-daemon/u0a200 for app.tekit',
    '01-01 00:00:01.010  100  200 E AndroidRuntime: FATAL EXCEPTION: main',
    '01-01 00:00:01.020  100  200 I tekit-adb: bootstrap helper starting',
    '01-01 00:00:01.030  100  200 I app.tekit: activation failed',
    '01-01 00:00:01.040  100  200 I PackageManager: Package app.tekit installed',
    '01-01 00:00:01.050  100  200 I chatty: uid=1000 unrelated noise',
];

function ok(overrides = {}) {
    return {
        argv: ['adb'],
        serial: null,
        code: 0,
        stdout: '',
        stderr: '',
        timedOut: false,
        error: null,
        timeoutMs: 0,
        ok: true,
        ...overrides,
    };
}

function failure(overrides = {}) {
    return ok({ code: 1, ok: false, ...overrides });
}

function createFakeAdb(options = {}) {
    const state = {
        serial: null,
        props: { ...PROPS, ...(options.props ?? {}) },
        daemon: options.daemon ?? 'running',
        bootstrap: options.bootstrap ?? 'ok',
        profileUser: options.profileUser ?? '10',
        managedInstall: options.managedInstall ?? 'ok',
        deviceOutput: options.deviceOutput ??
            'List of devices attached\nSER1\tdevice product:foo model:Pixel\n',
        logcat: options.logcat ?? LOGCAT,
        /** Lock screen state per read; the last one repeats. */
        keyguard: [...(options.keyguard ?? [false])],
    };
    // No `pm path app.tekit` branch: the installer verifies the managed package only, so a
    // main-user path lookup would fall through and be caught by the explicit command assertions.
    const calls = { devices: [], shell: [], push: [], exec: [], serials: [] };

    const adb = {
        calls,
        state,
        withSerial(serial) {
            calls.serials.push(serial);
            state.serial = serial;
            return adb;
        },
        devices() {
            calls.devices.push({});
            return ok({ stdout: state.deviceOutput });
        },
        getprop(name) {
            return adb.shell(['getprop', name]);
        },
        shell(args, timeoutMs) {
            const list = Array.isArray(args) ? args : [String(args)];
            calls.shell.push({ args: list, timeoutMs, serial: state.serial });
            const command = list.join(' ');
            if (command.startsWith('getprop ')) {
                return ok({ stdout: `${state.props[list[1]] ?? ''}\n` });
            }
            if (command === 'dumpsys user') {
                return ok({ stdout: 'UserInfo{0:Owner} state=RUNNING_UNLOCKED\n' });
            }
            if (command === 'dumpsys window policy') {
                const showing = state.keyguard.length > 1 ? state.keyguard.shift() : state.keyguard[0];
                return ok({ stdout: `      KeyguardStateMonitor\n        mIsShowing=${showing}\n` });
            }
            if (command === 'pidof tekit-daemon') {
                return state.daemon === 'running'
                    ? ok({ stdout: '4242\n' })
                    : failure();
            }
            if (command === 'dumpsys activity processes') {
                return ok({
                    stdout: state.daemon === 'running'
                        ? '  *APP* UID 2000 4242:tekit-daemon/u0a200\n'
                        : '  (no matching process)\n',
                });
            }
            if (command === 'dumpsys package app.tekit') {
                return ok({ stdout: 'versionCode=55 versionName=2.0.0\n' });
            }
            if (command === 'settings get global tekit_managed_profile_user') {
                if (state.profileUser === 'command-fail') {
                    return failure({ stderr: 'settings exploded' });
                }
                return ok({ stdout: `${state.profileUser}\n` });
            }
            if (command.startsWith('pm list packages --user ')) {
                if (state.managedInstall === 'command-fail') {
                    return failure({ stderr: 'pm exploded' });
                }
                if (state.managedInstall === 'ok') {
                    return ok({ stdout: 'package:app.tekit\n' });
                }
                if (state.managedInstall === 'other') {
                    return ok({ stdout: 'package:app.tekit.other\n' });
                }
                return ok({ stdout: '' });
            }
            if (command.startsWith('logcat ')) {
                if (state.logcat === 'fail') {
                    return failure({ stderr: 'logcat exploded' });
                }
                return ok({ stdout: `${state.logcat.join('\n')}\n` });
            }
            if (command.startsWith('rm -f ')) {
                return ok();
            }
            if (list.includes(BOOTSTRAP_CLASS)) {
                if (state.bootstrap === 'fail') {
                    return failure({ stdout: 'partial stdout', stderr: 'bootstrap exploded' });
                }
                if (state.bootstrap === 'timeout') {
                    return { ...failure(), timedOut: true, code: null, error: null };
                }
                return ok({ stdout: 'bootstrap ok\n' });
            }
            return ok();
        },
        push(src, dst, timeoutMs) {
            const content = fs.existsSync(src) ? fs.readFileSync(src, 'utf8') : null;
            calls.push.push({ src, dst, timeoutMs, content });
            return ok();
        },
        exec(args, timeoutMs) {
            calls.exec.push({ args, timeoutMs, serial: state.serial });
            return ok({ stdout: state.deviceOutput });
        },
    };
    return adb;
}

function fixture(t) {
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-pipeline-test-'));
    t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
    const apk = path.join(directory, 'app.apk');
    fs.writeFileSync(apk, 'APK-BYTES');
    return { directory, apk };
}

async function failWith(options) {
    let failure = null;
    await assert.rejects(
        runInstaller(options),
        (error) => {
            failure = error;
            return true;
        },
    );
    return failure;
}

test('runs all phases and passes the appConfig file with --app-config', async (t) => {
    const { apk, directory } = fixture(t);
    const adb = createFakeAdb();
    const config = {
        apk,
        serial: 'SER1',
        appConfig: { allowBluetooth: false, nested: { list: [1, 2] } },
        timeouts: TIMEOUTS,
    };
    const run = await runInstaller({ config, adb, log: () => {} });

    assert.deepEqual(run.phases.map((phase) => phase.name), PHASE_NAMES);
    assert.deepEqual(run.phases.map((phase) => phase.status), PHASE_NAMES.map(() => 'passed'));
    assert.equal(run.serial, 'SER1');
    assert.equal(run.daemonPid, 4242);
    assert.equal(run.versionCode, 55);
    assert.equal(run.versionName, '2.0.0');
    assert.equal(run.profileUserId, 10);

    assert.equal(adb.calls.push.length, 2);
    assert.equal(adb.calls.push[0].dst, REMOTE_APK);
    assert.equal(adb.calls.push[1].dst, REMOTE_APP_CONFIG);
    assert.equal(adb.calls.push[1].content, JSON.stringify(config.appConfig));
    assert.equal(fs.existsSync(adb.calls.push[1].src), false, 'the host temp file is removed');

    const bootstrap = adb.calls.shell.find((call) => call.args.includes(BOOTSTRAP_CLASS));
    assert.deepEqual(bootstrap.args, bootstrapArgs(REMOTE_APK, REMOTE_APP_CONFIG));
    assert.equal(bootstrap.args[bootstrap.args.length - 2], '--app-config');
    assert.equal(bootstrap.args[bootstrap.args.length - 1], REMOTE_APP_CONFIG);

    const removals = adb.calls.shell
        .filter((call) => call.args[0] === 'rm')
        .map((call) => call.args[2]);
    assert.ok(removals.includes(REMOTE_APK));
    assert.ok(removals.includes(REMOTE_APP_CONFIG));

    assert.equal(adb.calls.shell.some((call) => call.args[0] === 'logcat'), false,
        'a successful run reads no logcat');
    assert.deepEqual(fs.readdirSync(directory), ['app.apk'], 'the run writes no files');
});

test('does not create or pass an appConfig file when the config omits it', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb();
    const config = { apk, serial: 'SER1', timeouts: TIMEOUTS };
    const run = await runInstaller({ config, adb, log: () => {} });

    assert.equal(run.phases.every((phase) => phase.status === 'passed'), true);
    assert.equal(adb.calls.push.length, 1);
    const bootstrap = adb.calls.shell.find((call) => call.args.includes(BOOTSTRAP_CLASS));
    assert.deepEqual(bootstrap.args, bootstrapArgs(REMOTE_APK, null));
    assert.equal(bootstrap.args.includes('--app-config'), false);
    const removals = adb.calls.shell
        .filter((call) => call.args[0] === 'rm')
        .map((call) => call.args[2]);
    assert.deepEqual(removals, [REMOTE_APK]);
});

test('passes a null appConfig as the JSON literal null', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb();
    const config = { apk, serial: 'SER1', appConfig: null, timeouts: TIMEOUTS };
    await runInstaller({ config, adb, log: () => {} });
    assert.equal(adb.calls.push[1].content, 'null');
});

test('passes non-object appConfig values unchanged', async (t) => {
    for (const value of ['text', [1, 2], false, 0]) {
        const { apk } = fixture(t);
        const adb = createFakeAdb();
        const config = { apk, serial: 'SER1', appConfig: value, timeouts: TIMEOUTS };
        await runInstaller({ config, adb, log: () => {} });
        assert.equal(adb.calls.push[1].content, JSON.stringify(value));
    }
});

test('writes the appConfig source text without normalizing it', async (t) => {
    const { directory, apk } = fixture(t);
    const text = `{"apk":${JSON.stringify(apk)},"appConfig": { "z": 1, "list": [1, 2] }}`;
    const config = normalizeConfig(JSON.parse(text), {
        source: 'test',
        text,
        configDir: directory,
        repoRoot: directory,
        cwd: directory,
    });
    assert.equal(config.appConfigRaw, '{ "z": 1, "list": [1, 2] }');

    const adb = createFakeAdb();
    await runInstaller({ config: { ...config, serial: 'SER1', timeouts: TIMEOUTS }, adb, log: () => {} });
    assert.equal(adb.calls.push[1].content, '{ "z": 1, "list": [1, 2] }');
});

test('verifies only the managed profile and App, with no main-user package check', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ profileUser: '10' });
    const run = await runInstaller({
        config: { apk, serial: 'SER1', timeouts: TIMEOUTS },
        adb,
        log: () => {},
    });

    assert.equal(run.profileUserId, 10);
    const commands = adb.calls.shell.map((call) => call.args.join(' '));
    const marker = commands.indexOf('settings get global tekit_managed_profile_user');
    const managed = commands.indexOf('pm list packages --user 10 app.tekit');
    const dump = commands.indexOf('dumpsys package app.tekit');
    assert.equal(commands.includes('pm path app.tekit'), false,
        'no main-user package path is checked');
    assert.equal(commands.some((command) => command.startsWith('pm path')), false);
    assert.ok(marker >= 0);
    assert.ok(managed > marker, 'the managed package is checked after the marker');
    assert.ok(dump > managed, 'the version metadata is read after the managed package check');

    const installPhase = run.phases.find((phase) => phase.name === 'install');
    assert.equal(installPhase.status, 'passed');
    assert.match(installPhase.detail, /managed profile user 10/);
    assert.doesNotMatch(installPhase.detail, /main/);
});

test('fails install when the bootstrap marker is missing or invalid', async (t) => {
    for (const value of ['null', '', 'abc', '0', '-1', '1.5', '010']) {
        const { apk } = fixture(t);
        const adb = createFakeAdb({ profileUser: value });
        const error = await failWith({
            config: { apk, serial: 'SER1', timeouts: TIMEOUTS },
            adb,
            log: () => {},
        });

        assert.equal(error.run.failedPhase, 'install', `marker ${JSON.stringify(value)}`);
        assert.equal(error.run.profileUserId, null);
        assert.match(error.message, /bootstrap marker tekit_managed_profile_user/);
        assert.match(error.message, /was not written/);
        assert.equal(
            adb.calls.shell.some((call) => call.args.join(' ').startsWith('pm list packages --user ')),
            false,
        );
    }
});

test('fails install when the profile marker cannot be read', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ profileUser: 'command-fail' });
    const error = await failWith({
        config: { apk, serial: 'SER1', timeouts: TIMEOUTS },
        adb,
        log: () => {},
    });

    assert.equal(error.run.failedPhase, 'install');
    assert.equal(error.run.profileUserId, null);
    assert.match(error.message, /reading the bootstrap marker tekit_managed_profile_user failed/);
    assert.match(error.message, /settings exploded/);
});

test('fails install when app.tekit is not installed for the managed profile user', async (t) => {
    for (const managedInstall of ['missing', 'other', 'command-fail']) {
        const { apk } = fixture(t);
        const adb = createFakeAdb({ profileUser: '10', managedInstall });
        const error = await failWith({
            config: { apk, serial: 'SER1', timeouts: TIMEOUTS },
            adb,
            log: () => {},
        });

        assert.equal(error.run.failedPhase, 'install', managedInstall);
        assert.equal(error.run.profileUserId, 10);
        assert.equal(error.run.versionCode, null, 'no package version is read before the managed check');
        assert.match(error.message, /app\.tekit is not installed for managed profile user 10/);

        const call = adb.calls.shell.find(
            (entry) => entry.args.join(' ') === 'pm list packages --user 10 app.tekit',
        );
        assert.ok(call, 'the managed-user package list command is used');
        const commands = adb.calls.shell.map((entry) => entry.args.join(' '));
        assert.equal(commands.some((command) => command.startsWith('pm path')), false,
            'the main-user package path is never checked');
        const report = formatFailureReport(error.run);
        assert.match(report, /^installer: failed at install\n/);
        assert.match(report, /not installed for managed profile user 10/);
    }
});

test('fails at daemon, prints the phase, error and filtered logcat tail', async (t) => {
    const { apk, directory } = fixture(t);
    const adb = createFakeAdb({ daemon: 'missing' });
    let clock = 0;
    const now = () => {
        clock += 5_000;
        return clock;
    };
    const config = { apk, serial: 'SER1', appConfig: { x: 1 }, timeouts: TIMEOUTS };

    const error = await failWith({ config, adb, log: () => {}, now, sleep: async () => {} });

    assert.equal(error instanceof InstallerError, true);
    assert.equal(error.run.failedPhase, 'daemon');
    assert.equal(error.run.outDir, undefined);
    assert.equal(error.outDir, undefined);
    assert.match(error.message, /tekit-daemon is not running/);
    assert.match(error.message, /EngineerMode/);
    assert.match(error.message, /target=managed/);
    assert.match(error.message, /bootstrap log/);
    assert.match(error.message, /profile marker/);
    assert.match(error.message, /logcat/);
    assert.doesNotMatch(error.message, /accessibility|Open the App/);
    assert.deepEqual(fs.readdirSync(directory), ['app.apk'], 'the failure writes no files');

    const logcatCall = adb.calls.shell.find((call) => call.args[0] === 'logcat');
    assert.deepEqual(logcatCall.args, ['logcat', '-d', '-v', 'threadtime', '-t', '4000']);
    assert.equal(logcatCall.timeoutMs, 30_000);

    const report = formatFailureReport(error.run);
    assert.match(report, /^installer: failed at daemon\n/);
    assert.match(report, /tekit-daemon is not running/);
    assert.match(report, /ActivityManager: Start proc 4242:tekit-daemon/);
    assert.match(report, /AndroidRuntime: FATAL EXCEPTION/);
    assert.match(report, /app\.tekit: activation failed/);
    assert.match(report, /PackageManager: Package app\.tekit installed/);
    assert.doesNotMatch(report, /unrelated noise/, 'unrelated logcat lines are filtered out');
    assert.match(report, /installer: logcat \(last 5 of 5 matching lines, logcat -d -v threadtime -t 4000\):/);
    assert.doesNotMatch(report, /diagnostics|summary\.json|\.png|\.xml/);

    const removals = adb.calls.shell
        .filter((call) => call.args[0] === 'rm')
        .map((call) => call.args[2]);
    assert.ok(removals.includes(REMOTE_APK));
    assert.ok(removals.includes(REMOTE_APP_CONFIG));
});

test('keeps only the last 100 matching logcat lines', async (t) => {
    const { apk } = fixture(t);
    const lines = [];
    for (let index = 0; index < 150; index += 1) {
        lines.push(`01-01 00:00:01.000  100  200 I app.tekit: entry ${String(index).padStart(3, '0')}`);
    }
    const adb = createFakeAdb({ daemon: 'missing', logcat: lines });
    let clock = 0;
    const now = () => {
        clock += 5_000;
        return clock;
    };
    const config = { apk, serial: 'SER1', timeouts: TIMEOUTS };

    const error = await failWith({ config, adb, log: () => {}, now, sleep: async () => {} });
    const report = formatFailureReport(error.run);

    assert.match(report, /installer: logcat \(last 100 of 150 matching lines/);
    assert.match(report, /entry 050/);
    assert.match(report, /entry 149/);
    assert.doesNotMatch(report, /entry 049/);
    const logcatLines = report.split('\n').filter((line) => line.includes('app.tekit: entry'));
    assert.equal(logcatLines.length, 100);
});

test('fails at bootstrap, prints helper stdout/stderr and still cleans up', async (t) => {
    const { apk, directory } = fixture(t);
    const adb = createFakeAdb({ bootstrap: 'fail' });
    const config = { apk, serial: 'SER1', appConfig: { x: 1 }, timeouts: TIMEOUTS };

    const error = await failWith({ config, adb, log: () => {} });

    assert.equal(error.run.failedPhase, 'bootstrap');
    assert.deepEqual(fs.readdirSync(directory), ['app.apk'], 'the failure writes no files');

    const report = formatFailureReport(error.run);
    assert.match(report, /^installer: failed at bootstrap\n/);
    assert.match(report, /bootstrap exploded/);
    assert.match(report, /partial stdout/);
    assert.match(report, /installer: helper output:/);
    assert.match(report, /--app-config/);

    const removals = adb.calls.shell
        .filter((call) => call.args[0] === 'rm')
        .map((call) => call.args[2]);
    assert.ok(removals.includes(REMOTE_APK));
    assert.ok(removals.includes(REMOTE_APP_CONFIG));
});

test('records a logcat failure without replacing the primary error', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ daemon: 'missing', logcat: 'fail' });
    let clock = 0;
    const now = () => {
        clock += 5_000;
        return clock;
    };
    const config = { apk, serial: 'SER1', timeouts: TIMEOUTS };

    const error = await failWith({ config, adb, log: () => {}, now, sleep: async () => {} });
    const report = formatFailureReport(error.run);

    assert.equal(error.run.failedPhase, 'daemon');
    assert.match(error.message, /tekit-daemon is not running/);
    assert.match(report, /^installer: failed at daemon\n/);
    assert.match(report, /tekit-daemon is not running/);
    assert.match(report, /installer: logcat unavailable: .*logcat exploded/);
    assert.doesNotMatch(report, /installer: logcat \(/);
});

test('reports an early failure without adb as an unavailable logcat', async (t) => {
    const { directory } = fixture(t);
    const adb = createFakeAdb();
    const config = {
        apk: path.join(directory, 'missing.apk'),
        serial: 'SER1',
        timeouts: TIMEOUTS,
    };

    const error = await failWith({ config, adb, log: () => {} });
    const report = formatFailureReport(error.run);

    assert.equal(error.run.failedPhase, 'device');
    assert.match(report, /^installer: failed at device\n/);
    assert.match(report, /APK not found/);
    assert.match(report, /installer: logcat unavailable: adb was not resolved/);
    assert.equal(adb.calls.shell.length, 0);
});

test('refuses more than one online device without a serial', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({
        deviceOutput: 'List of devices attached\nA\tdevice\nB\tdevice\n',
    });
    const config = { apk, timeouts: TIMEOUTS };
    await assert.rejects(
        runInstaller({ config, adb, log: () => {} }),
        /more than one online adb device/,
    );
});

test('waits until the lock screen of an unlocked user is dismissed', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ keyguard: [true, true, false] });
    const lines = [];
    const run = await runInstaller({
        config: { apk, timeouts: TIMEOUTS },
        adb,
        pollIntervalMs: 1,
        log: (line) => lines.push(line),
    });

    assert.deepEqual(run.phases.map((phase) => phase.status), PHASE_NAMES.map(() => 'passed'));
    assert.equal(lines.filter((line) => line.includes('dismiss the lock screen')).length, 1);
});

test('a lock screen that stays fails the unlock phase before anything is pushed', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ keyguard: [true] });
    const error = await failWith({
        config: { apk, timeouts: TIMEOUTS },
        adb,
        pollIntervalMs: 50,
        log: () => {},
    });

    assert.match(error.message, /the lock screen is showing/);
    assert.equal(adb.calls.push.length, 0);
});

test('a device that locks again during the push is not driven', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ keyguard: [false, true] });
    const error = await failWith({
        config: { apk, timeouts: TIMEOUTS },
        adb,
        pollIntervalMs: 50,
        log: () => {},
    });

    assert.match(error.message, /the lock screen is showing/);
    assert.equal(adb.calls.shell.some((call) => call.args.includes(BOOTSTRAP_CLASS)), false);
});
