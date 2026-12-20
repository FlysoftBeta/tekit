'use strict';

const assert = require('node:assert/strict');
const { createHash } = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { normalizeConfig } = require('../config');
const {
    BOOTSTRAP_CLASS,
    PHASE_NAMES,
    InstallerError,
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

const APK_BYTES = 'APK-BYTES';
const APK_SHA256 = createHash('sha256').update(APK_BYTES).digest('hex');
const READY_PREFIX = `tekit-adb: primary-ready user=10 versionCode=110 sha256=${APK_SHA256}`;
const PRODUCT_VERSION_FIELD = 'productVersion=3.0.0';
const READY_LINE = `${READY_PREFIX} ${PRODUCT_VERSION_FIELD}`;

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
    const stagedFiles = options.stagedFiles ?? new Map();
    const state = {
        serial: null,
        props: { ...PROPS, ...(options.props ?? {}) },
        daemon: options.daemon ?? 'running',
        bootstrap: options.bootstrap ?? 'ok',
        daemonAssist: options.daemonAssist ?? 'process-observed',
        receipt: options.receipt ?? `${READY_PREFIX} versionName=tekit ${PRODUCT_VERSION_FIELD}`,
        deviceOutput: options.deviceOutput ??
            'List of devices attached\nSER1\tdevice product:foo model:Pixel\n',
        logcat: options.logcat ?? LOGCAT,
        /** Lock screen state per read; the last one repeats. */
        keyguard: [...(options.keyguard ?? [false])],
        userDump: [...(options.userDump ?? ['Started users state: [0=RUNNING_UNLOCKED, 10=RUNNING_UNLOCKED]'])],
    };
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
            if (command.startsWith('logcat ')) {
                if (state.logcat === 'fail') {
                    return failure({ stderr: 'logcat exploded' });
                }
                return ok({ stdout: `${state.logcat.join('\n')}\n` });
            }
            if (command.startsWith('rm -f ')) {
                for (const file of list.slice(2)) {
                    stagedFiles.delete(file);
                }
                return ok();
            }
            if (list.includes(BOOTSTRAP_CLASS)) {
                const receipt = state.receipt;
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
                if (state.bootstrap === 'legacy-receipt') {
                    return ok({ stdout: `${READY_PREFIX} versionName=tekit\n` });
                }
                if (state.bootstrap === 'stderr-receipt') {
                    return ok({ stderr: `${receipt}\n` });
                }
                if (state.bootstrap === 'duplicate-receipt') {
                    return ok({ stdout: `${receipt}\n${receipt}\n` });
                }
                if (state.bootstrap === 'mixed-receipts') {
                    return ok({ stdout: `${receipt}\ntekit-adb: primary-ready user=10 versionCode=55\n` });
                }
                if (state.bootstrap === 'indented-duplicate') {
                    return ok({ stdout: `${receipt}\n  ${receipt}\n` });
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
            if (calls.push.length === options.failedPush) {
                stagedFiles.set(dst, content.slice(0, 1));
                return failure({ stderr: 'connection interrupted during push' });
            }
            stagedFiles.set(dst, content);
            return ok();
        },
        exec(args, timeoutMs) {
            calls.exec.push({ args, timeoutMs, serial: state.serial });
            return ok({ stdout: state.deviceOutput });
        },
    };
    return adb;
}

function fixture(t, apkBytes = APK_BYTES) {
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-pipeline-test-'));
    t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
    const apk = path.join(directory, 'app.apk');
    fs.writeFileSync(apk, apkBytes);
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

function removalCommands(adb) {
    return adb.calls.shell.filter((call) => call.args[0] === 'rm').map((call) => call.args);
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
    const logs = [];
    const run = await runInstaller({ config, adb, log: (line) => logs.push(line) });

    assert.deepEqual(run.phases.map((phase) => phase.name), PHASE_NAMES);
    assert.deepEqual(run.phases.map((phase) => phase.status), PHASE_NAMES.map(() => 'passed'));
    assert.equal(run.serial, 'SER1');
    assert.equal(run.daemonPid, 4242);
    assert.equal(run.daemonAssist, 'process-observed');
    assert.equal(run.versionCode, 110);
    assert.equal(run.versionName, 'tekit');
    assert.equal(run.productVersion, '3.0.0');
    assert.equal(run.profileUserId, 10);

    assert.equal(adb.calls.push.length, 2);
    const [remoteApk, remoteAppConfig] = adb.calls.push.map((call) => call.dst);
    assert.match(remoteApk, /^\/data\/local\/tmp\/tekit-installer-[a-f0-9]{32}\.apk$/);
    assert.equal(remoteAppConfig, `${remoteApk.slice(0, -4)}-app-config.json`);
    assert.ok(logs.some((line) => line.includes(`to ${remoteApk}`)));
    assert.ok(logs.some((line) => line.includes(`appConfig to ${remoteAppConfig}`)));
    assert.equal(adb.calls.push[1].content, JSON.stringify(config.appConfig));
    assert.equal(fs.existsSync(adb.calls.push[1].src), false, 'the host temp file is removed');

    const bootstrap = adb.calls.shell.find((call) => call.args.includes(BOOTSTRAP_CLASS));
    assert.deepEqual(bootstrap.args, [
        `CLASSPATH=${remoteApk}`, 'app_process', '/system/bin', '--nice-name=tekit-adb',
        BOOTSTRAP_CLASS, remoteApk, '--app-config', remoteAppConfig,
    ]);
    assert.ok(run.bootstrapLog.startsWith(`$ adb -s SER1 shell ${bootstrap.args.join(' ')}\n`));

    assert.deepEqual(removalCommands(adb), [['rm', '-f', remoteApk], ['rm', '-f', remoteAppConfig]]);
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
    const remoteApk = adb.calls.push[0].dst;
    const bootstrap = adb.calls.shell.find((call) => call.args.includes(BOOTSTRAP_CLASS));
    assert.deepEqual(bootstrap.args, [
        `CLASSPATH=${remoteApk}`, 'app_process', '/system/bin', '--nice-name=tekit-adb',
        BOOTSTRAP_CLASS, remoteApk,
    ]);
    assert.deepEqual(removalCommands(adb), [['rm', '-f', remoteApk]]);
});

test('overlapping installs of the same APK pass each invocation its own appConfig', async (t) => {
    const { apk } = fixture(t);
    const stagedFiles = new Map();
    const configsSeen = [];
    function installer(autoActivation, sleep) {
        const adb = createFakeAdb({ stagedFiles, keyguard: sleep ? [false, true, false] : [false] });
        const shell = adb.shell;
        adb.shell = (args, timeoutMs) => {
            if (args.includes(BOOTSTRAP_CLASS)) {
                const [base, option, config] = args.slice(-3);
                assert.equal(stagedFiles.get(base), APK_BYTES);
                assert.equal(option, '--app-config');
                configsSeen.push(JSON.parse(stagedFiles.get(config)));
            }
            return shell(args, timeoutMs);
        };
        return runInstaller({
            config: { apk, appConfig: { autoActivation }, timeouts: TIMEOUTS },
            adb, sleep, log: () => {},
        });
    }

    await installer(false, () => installer(true));
    assert.deepEqual(configsSeen, [{ autoActivation: true }, { autoActivation: false }]);
    assert.equal(stagedFiles.size, 0);
});

for (const failedPush of [1, 2]) {
    const input = failedPush === 1 ? 'APK' : 'appConfig';
    test(`a partial ${input} push cleans up its files while another run waits for Bootstrap`, async (t) => {
        const { apk } = fixture(t);
        const { apk: secondApk } = fixture(t, 'DIFFERENT-APK');
        const stagedFiles = new Map();
        const first = createFakeAdb({ stagedFiles, keyguard: [false, true, false] });
        const second = createFakeAdb({ stagedFiles, failedPush });
        const appConfig = { first: true };
        let secondError;

        const run = await runInstaller({
            config: { apk, appConfig, timeouts: TIMEOUTS },
            adb: first,
            log: () => {},
            sleep: async () => {
                const [remoteApk, remoteAppConfig] = first.calls.push.map((call) => call.dst);
                const firstFiles = new Map([
                    [remoteApk, APK_BYTES],
                    [remoteAppConfig, JSON.stringify(appConfig)],
                ]);
                assert.deepEqual(stagedFiles, firstFiles);
                secondError = await failWith({
                    config: { apk: secondApk, appConfig: { first: false }, timeouts: TIMEOUTS },
                    adb: second,
                    log: () => {},
                });
                assert.deepEqual(stagedFiles, firstFiles);
            },
        });

        assert.equal(secondError.run.failedPhase, 'push');
        const secondPaths = second.calls.push.map((call) => call.dst);
        assert.ok(secondError.message.includes(`adb push to ${secondPaths.at(-1)} failed`));
        assert.match(secondError.message, /connection interrupted during push/);
        assert.equal(secondPaths.length, failedPush);
        const firstPaths = first.calls.push.map((call) => call.dst);
        assert.ok(secondPaths.every((file) => !firstPaths.includes(file)));
        assert.deepEqual(removalCommands(second), secondPaths.map((file) => ['rm', '-f', file]));
        assert.equal(second.calls.shell.some((call) => call.args.includes(BOOTSTRAP_CLASS)), false);
        assert.equal(run.profileUserId, 10);
        const bootstrap = first.calls.shell.find((call) => call.args.includes(BOOTSTRAP_CLASS));
        assert.deepEqual(bootstrap.args.slice(-3), [firstPaths[0], '--app-config', firstPaths[1]]);
        assert.equal(stagedFiles.size, 0);
    });
}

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

test('verifies the deployment from the receipt without shell settings or package queries', async (t) => {
    const { apk } = fixture(t);
    const adb = createFakeAdb({ receipt: `${READY_LINE}\r\r` });
    const run = await runInstaller({
        config: { apk, serial: 'SER1', timeouts: TIMEOUTS },
        adb,
        log: () => {},
    });

    assert.equal(run.profileUserId, 10);
    assert.equal(run.versionCode, 110);
    assert.equal(run.versionName, null);
    assert.equal(run.productVersion, '3.0.0');
    const commands = adb.calls.shell.map((call) => call.args.join(' '));
    assert.equal(commands.some((command) => /^(settings |pm |dumpsys package\b)/.test(command)), false);

    const installPhase = run.phases.find((phase) => phase.name === 'install');
    assert.equal(installPhase.status, 'passed');
    assert.equal(installPhase.detail, 'productVersion=3.0.0 versionCode=110; managed profile user 10');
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
        assert.equal(run.phases.find((phase) => phase.name === 'install').status, 'passed');
        assert.equal(run.phases.find((phase) => phase.name === 'daemon').status, 'warning');
        assert.equal(adb.calls.shell.some((call) => call.args[0] === 'pidof'), false);
    }
});

test('rejects an APK digest mismatch even after an assistance timeout', async (t) => {
    const { apk } = fixture(t);
    const otherDigest = '0'.repeat(64);
    const receipt = READY_LINE.replace(APK_SHA256, otherDigest);
    for (const bootstrap of ['ok', 'timeout-after-ready']) {
        const adb = createFakeAdb({ bootstrap, receipt });
        const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });

        assert.equal(error.run.failedPhase, 'install');
        assert.equal(error.run.profileUserId, null);
        assert.equal(error.run.versionCode, null);
        assert.equal(error.run.versionName, null);
        assert.equal(error.run.productVersion, null);
        assert.match(error.message, /installed APK SHA-256 differs from the local APK/);
        assert.ok(error.message.includes(otherDigest));
        assert.ok(error.message.includes(APK_SHA256));
        assert.equal(adb.calls.shell.some((call) => call.args[0] === 'pidof'), false);
        assert.match(formatFailureReport(error.run), /^installer: failed at install\n/);
    }
});

test('fails without exactly one valid Primary readiness result on helper stdout', async (t) => {
    const { apk } = fixture(t);
    for (const bootstrap of [
        'timeout',
        'no-result',
        'legacy-launch',
        'legacy-receipt',
        'stderr-receipt',
        'duplicate-receipt',
        'mixed-receipts',
        'indented-duplicate',
        'malformed-receipt',
    ]) {
        const adb = createFakeAdb({
            bootstrap,
            logcat: [`01-02 12:34:56.000  1000  1000 I ${READY_LINE}`],
        });
        const error = await failWith({ config: { apk, timeouts: TIMEOUTS }, adb, log: () => {} });
        assert.equal(error.run.failedPhase, 'bootstrap', bootstrap);
        assert.equal(error.run.profileUserId, null, bootstrap);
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
    assert.deepEqual(removalCommands(adb), [['rm', '-f', adb.calls.push[0].dst]]);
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
    const bootstrap = adb.calls.shell.find((call) => call.args.includes(BOOTSTRAP_CLASS));
    assert.ok(report.includes(`$ adb -s SER1 shell ${bootstrap.args.join(' ')}\n`));

    assert.deepEqual(removalCommands(adb), adb.calls.push.map((call) => ['rm', '-f', call.dst]));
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
