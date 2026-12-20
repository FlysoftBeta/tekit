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
        daemonAssist: options.daemonAssist ?? 'process-observed',
        profileUser: options.profileUser ?? '10',
        profileMarkerLineEnding: options.profileMarkerLineEnding ?? '\n',
        managedInstall: options.managedInstall ?? 'ok',
        installedVersion: options.installedVersion ?? 55,
        deviceOutput: options.deviceOutput ??
            'List of devices attached\nSER1\tdevice product:foo model:Pixel\n',
        logcat: options.logcat ?? LOGCAT,
        /** Lock screen state per read; the last one repeats. */
        keyguard: [...(options.keyguard ?? [false])],
        userDump: [...(options.userDump ?? ['Started users state: [0=RUNNING_UNLOCKED, 10=RUNNING_UNLOCKED]'])],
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
                const userDump = state.userDump.length > 1 ? state.userDump.shift() : state.userDump[0];
                return ok({ stdout: `${userDump}\n` });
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
                return ok({ stdout: `versionCode=${state.installedVersion} versionName=2.0.0\n` });
            }
            if (command === 'settings get global tekit_managed_profile_user') {
                if (state.profileUser === 'command-fail') {
                    return failure({ stderr: 'settings exploded' });
                }
                return ok({ stdout: `${state.profileUser}${state.profileMarkerLineEnding}` });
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
                const receipt = 'tekit-adb: primary-ready user=10 versionCode=55';
                if (state.bootstrap === 'fail') {
                    return failure({ stdout: 'partial stdout', stderr: 'bootstrap exploded' });
                }
                if (state.bootstrap === 'timeout') {
                    return failure({ timedOut: true, code: null });
                }
                if (state.bootstrap === 'timeout-after-ready') {
                    return failure({ timedOut: true, code: null, stdout: `${receipt}\n` });
                }
                if (state.bootstrap === 'no-result') {
                    return ok({ stdout: 'bootstrap ok\n' });
                }
                if (state.bootstrap === 'legacy-launch') {
                    return ok({ stdout: 'tekit-adb: primary-launched user=10\n' });
                }
                if (state.bootstrap === 'stderr-receipt') {
                    return ok({ stderr: `${receipt}\n` });
                }
                if (state.bootstrap === 'duplicate-receipt') {
                    return ok({ stdout: `${receipt}\n${receipt}\n` });
                }
                if (state.bootstrap === 'malformed-receipt') {
                    return ok({ stdout: `${receipt} extra\n` });
                }
                if (state.bootstrap === 'nonzero-after-ready') {
                    return failure({ code: 1, stdout: `${receipt}\n`, stderr: 'bootstrap exploded' });
                }
                return ok({ stdout: `${receipt}\ntekit-adb: daemon-assist ${state.daemonAssist}\n` });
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
    assert.equal(run.daemonAssist, 'process-observed');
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
    assert.deepEqual(removals, [REMOTE_APK, REMOTE_APP_CONFIG]);
    assert.equal(fs.existsSync(path.dirname(adb.calls.push[1].src)), false);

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
    const adb = createFakeAdb({ profileUser: '10', profileMarkerLineEnding: '\r\n' });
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
    const invalidMarkers = [
        'null', '', 'abc', '0', '-1', '+10', '1.5', '010', ' 10', '10\t', '10\n', '\n10',
        '\u0661\u0660', '100000',
    ];
    for (const value of invalidMarkers) {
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

test('reports a missing daemon process after verifying deployed Primary', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ daemon: 'missing' });
    let clock = 0;
    const now = () => clock += 5_000;
    const config = { apk, serial: 'SER1', timeouts: TIMEOUTS };

    const run = await runInstaller({ config, adb, log: () => {}, now, sleep: async () => {} });

    assert.equal(run.profileUserId, 10);
    assert.equal(run.daemonAssist, 'process-unobserved');
    assert.equal(run.daemonPid, null);
    assert.equal(run.phases.find((phase) => phase.name === 'install').status, 'passed');
    assert.equal(run.phases.find((phase) => phase.name === 'daemon').status, 'warning');
    assert.equal(run.phases.at(-1).status, 'passed');
});

test('verifies the deployment after optional assistance fails or times out', async (t) => {
    const { apk } = fixture(t);
    for (const scenario of [
        { options: { daemonAssist: 'failed' }, outcome: 'failed' },
        { options: { bootstrap: 'timeout-after-ready' }, outcome: 'timed-out' },
    ]) {
        const adb = createFakeAdb(scenario.options);
        const run = await runInstaller({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });

        assert.equal(run.daemonAssist, scenario.outcome);
        assert.equal(run.profileUserId, 10);
        assert.equal(run.daemonPid, null);
        assert.equal(run.phases.find((phase) => phase.name === 'daemon').status, 'warning');
        const commands = adb.calls.shell.map((call) => call.args.join(' '));
        assert.ok(commands.includes('settings get global tekit_managed_profile_user'));
        assert.ok(commands.includes('pm list packages --user 10 app.tekit'));
    }
});

test('fails on a marker for a different target after optional assistance fails', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ profileUser: '11', daemonAssist: 'failed' });
    const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });

    assert.equal(error.run.failedPhase, 'install');
    assert.match(error.message, /managed profile user 11.*verified Primary readiness in user 10/);
    assert.equal(adb.calls.shell.some((call) => call.args[0] === 'pidof'), false);
});

test('fails without exactly one valid Primary readiness result on helper stdout', async (t) => {
    const { apk } = fixture(t);
    for (const bootstrap of [
        'timeout',
        'no-result',
        'legacy-launch',
        'stderr-receipt',
        'duplicate-receipt',
        'malformed-receipt',
    ]) {
        const adb = createFakeAdb({
            bootstrap,
            logcat: ['01-02 12:34:56.000  1000  1000 I tekit-adb: primary-ready user=10 versionCode=55'],
        });
        const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });
        assert.equal(error.run.failedPhase, 'bootstrap');
        assert.match(error.message, /Primary readiness/);
    }
});

test('fails when the helper exits nonzero after printing readiness', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ bootstrap: 'nonzero-after-ready' });
    const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });
    assert.equal(error.run.failedPhase, 'bootstrap');
    assert.match(error.message, /bootstrap helper failed \(exit 1\)/);
});

test('fails when the installed version differs from the Primary readiness result', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ installedVersion: 56 });
    const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });
    assert.equal(error.run.failedPhase, 'install');
    assert.match(error.message, /installed APK has versionCode=56.*readiness with versionCode=55/);
});

test('keeps only the last 100 matching logcat lines', async (t) => {
    const { apk } = fixture(t);
    const lines = [];
    for (let index = 0; index < 150; index += 1) {
        lines.push(`01-01 00:00:01.000  100  200 I app.tekit: entry ${String(index).padStart(3, '0')}`);
    }
    const adb = createFakeAdb({ bootstrap: 'fail', logcat: lines });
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

test('cleans up a partial local config and only the staged APK when writing fails', async (t) => {
    const { directory, apk } = fixture(t);
    const adb = createFakeAdb();
    const config = { apk, serial: 'SER1', appConfig: {}, timeouts: TIMEOUTS };
    t.mock.method(os, 'tmpdir', () => directory);
    const write = fs.writeFileSync;
    t.mock.method(fs, 'writeFileSync', (file) => {
        assert.equal(path.basename(file), 'app-config.json');
        write(file, '{');
        throw new Error('disk full');
    });

    const error = await failWith({ config, adb, log: () => {} });
    assert.equal(error.run.failedPhase, 'push');
    assert.match(error.message, /disk full/);
    assert.deepEqual(fs.readdirSync(directory), ['app.apk']);
    assert.deepEqual(adb.calls.shell.filter(call => call.args[0] === 'rm').map(call => call.args[2]), [REMOTE_APK]);
    assert.equal(adb.calls.shell.some(call => call.args.includes(BOOTSTRAP_CLASS)), false);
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
    assert.deepEqual(removals, [REMOTE_APK, REMOTE_APP_CONFIG]);
    assert.equal(fs.existsSync(path.dirname(adb.calls.push[1].src)), false);
});

test('records a logcat failure without replacing the primary error', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ bootstrap: 'fail', logcat: 'fail' });
    const config = { apk, serial: 'SER1', timeouts: TIMEOUTS };

    const error = await failWith({ config, adb, log: () => {} });
    const report = formatFailureReport(error.run);

    assert.ok(error instanceof InstallerError);
    assert.equal(error.run.failedPhase, 'bootstrap');
    assert.match(error.message, /bootstrap exploded/);
    assert.match(report, /^installer: failed at bootstrap\n/);
    assert.match(report, /bootstrap exploded/);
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

test('a running unlocked work profile cannot satisfy the main user preflight', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({
        userDump: ['UserInfo{0:Owner:13} state=RUNNING_LOCKED\nUserInfo{10:Work:30} state=RUNNING_UNLOCKED'],
    });
    let clock = 0;
    const now = () => clock += 5_000;
    const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, now, log: () => {} });

    assert.equal(error.run.failedPhase, 'unlock');
    assert.match(error.message, /Main User 0 is not running unlocked \(RUNNING_LOCKED\)/);
    assert.equal(adb.calls.push.length, 0);
});

test('resumes when Main User unlocks while the work profile is already unlocked', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({
        userDump: [
            'Started users state: [0=RUNNING_LOCKED, 10=RUNNING_UNLOCKED]',
            'Started users state: {0=1, 10=3}',
            'Started users state: [0=RUNNING_UNLOCKED, 10=RUNNING_UNLOCKED]',
        ],
    });
    const run = await runInstaller({ config: { apk, timeouts: TIMEOUTS }, adb, sleep: async () => {}, log: () => {} });

    assert.equal(run.profileUserId, 10);
    assert.equal(adb.calls.shell.filter((call) => call.args.join(' ') === 'dumpsys user').length, 4);
    assert.equal(adb.calls.push.length, 1);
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
