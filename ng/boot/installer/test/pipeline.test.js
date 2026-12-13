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
    REMOTE_ROW_CHECK,
    REMOTE_ROW_LOG,
    REMOTE_ROW_STATUS,
    InstallerError,
    bootstrapArgs,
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
        install: options.install ?? 'ok',
        deviceOutput: options.deviceOutput ??
            'List of devices attached\nSER1\tdevice product:foo model:Pixel\n',
        row: options.row ?? null,
    };
    const calls = { devices: [], shell: [], push: [], pull: [], exec: [], serials: [] };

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
            if (command === 'pm path app.tekit') {
                return ok({
                    stdout: state.install === 'ok'
                        ? 'package:/data/app/app.tekit/base.apk\n'
                        : '',
                });
            }
            if (command === 'dumpsys package app.tekit') {
                return ok({ stdout: 'versionCode=55 versionName=2.0.0-ng\n' });
            }
            if (command.startsWith('logcat ')) {
                return ok();
            }
            if (command.startsWith('rm -f ')) {
                return ok();
            }
            if (list.includes(BOOTSTRAP_CLASS)) {
                if (state.bootstrap === 'fail') {
                    return failure({ stderr: 'bootstrap exploded' });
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
        pull(remote, local, timeoutMs) {
            calls.pull.push({ remote, local, timeoutMs });
            const content = state.row === null ? undefined : state.row[path.basename(remote)];
            if (content === undefined) {
                return failure({ stderr: `adb: error: failed to stat remote object '${remote}'` });
            }
            fs.mkdirSync(path.dirname(local), { recursive: true });
            fs.writeFileSync(local, content);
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
    return {
        directory,
        apk,
        outDir: path.join(directory, 'out'),
    };
}

function summaryOf(outDir) {
    return JSON.parse(fs.readFileSync(path.join(outDir, 'summary.json'), 'utf8'));
}

test('runs all phases and passes the appConfig file with --app-config', async (t) => {
    const { apk, outDir } = fixture(t);
    const adb = createFakeAdb();
    const config = {
        apk,
        serial: 'SER1',
        appConfig: { allowBluetooth: false, nested: { list: [1, 2] } },
        timeouts: TIMEOUTS,
    };
    const run = await runInstaller({ config, adb, outDir, log: () => {} });

    assert.deepEqual(run.phases.map((phase) => phase.name), PHASE_NAMES);
    assert.deepEqual(run.phases.map((phase) => phase.status), PHASE_NAMES.map(() => 'passed'));
    assert.equal(run.serial, 'SER1');
    assert.equal(run.daemonPid, 4242);
    assert.equal(run.versionCode, 55);
    assert.equal(run.versionName, '2.0.0-ng');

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

    const summary = summaryOf(outDir);
    assert.equal(summary.appConfig, true);
    assert.equal(summary.appConfigRemote, REMOTE_APP_CONFIG);
    assert.equal(summary.daemonPid, 4242);
    assert.equal(summary.apk, apk);
    assert.equal(adb.calls.pull.length, 0, 'a successful run pulls no row files');
});

test('does not create or pass an appConfig file when the config omits it', async (t) => {
    const { apk, outDir } = fixture(t);
    const adb = createFakeAdb();
    const config = { apk, serial: 'SER1', timeouts: TIMEOUTS };
    const run = await runInstaller({ config, adb, outDir, log: () => {} });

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
    const { apk, outDir } = fixture(t);
    const adb = createFakeAdb();
    const config = { apk, serial: 'SER1', appConfig: null, timeouts: TIMEOUTS };
    await runInstaller({ config, adb, outDir, log: () => {} });
    assert.equal(adb.calls.push[1].content, 'null');
});

test('passes non-object appConfig values unchanged', async (t) => {
    for (const value of ['text', [1, 2], false, 0]) {
        const { apk, outDir } = fixture(t);
        const adb = createFakeAdb();
        const config = { apk, serial: 'SER1', appConfig: value, timeouts: TIMEOUTS };
        await runInstaller({ config, adb, outDir, log: () => {} });
        assert.equal(adb.calls.push[1].content, JSON.stringify(value));
    }
});

test('writes the appConfig source text without normalizing it', async (t) => {
    const { directory, apk, outDir } = fixture(t);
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
    await runInstaller({ config: { ...config, serial: 'SER1', timeouts: TIMEOUTS }, adb, outDir, log: () => {} });
    assert.equal(adb.calls.push[1].content, '{ "z": 1, "list": [1, 2] }');
});

test('fails at daemon and writes the diagnostics scene', async (t) => {
    const { apk, outDir } = fixture(t);
    const adb = createFakeAdb({ daemon: 'missing' });
    let clock = 0;
    const now = () => {
        clock += 5_000;
        return clock;
    };
    const config = { apk, serial: 'SER1', appConfig: { x: 1 }, timeouts: TIMEOUTS };

    await assert.rejects(
        runInstaller({ config, adb, outDir, log: () => {}, now, sleep: async () => {} }),
        (error) => {
            assert.equal(error instanceof InstallerError, true);
            assert.equal(error.run.failedPhase, 'daemon');
            assert.equal(error.outDir, outDir);
            return true;
        },
    );

    for (const name of [
        'summary.json',
        'device.txt',
        'package.txt',
        'logcat.txt',
        'bootstrap.log',
        'README.txt',
    ]) {
        assert.equal(fs.existsSync(path.join(outDir, name)), true, name);
    }
    const summary = summaryOf(outDir);
    assert.equal(summary.phases.find((phase) => phase.name === 'daemon').status, 'failed');
    assert.equal(summary.phases.find((phase) => phase.name === 'done').status, 'skipped');
    assert.match(summary.error, /tekit-daemon is not running/);

    const removals = adb.calls.shell
        .filter((call) => call.args[0] === 'rm')
        .map((call) => call.args[2]);
    assert.ok(removals.includes(REMOTE_APK));
    assert.ok(removals.includes(REMOTE_APP_CONFIG));
});

test('fails at bootstrap, still cleans up and records the helper output', async (t) => {
    const { apk, outDir } = fixture(t);
    const row = {
        'row.status': 'rc=1 present=no\n',
        'row.log': 'Error: the row command failed\n',
        'row-check.log': 'No result found.\n',
    };
    const adb = createFakeAdb({ bootstrap: 'fail', row });
    const config = { apk, serial: 'SER1', appConfig: { x: 1 }, timeouts: TIMEOUTS };

    await assert.rejects(
        runInstaller({ config, adb, outDir, log: () => {} }),
        (error) => {
            assert.equal(error.run.failedPhase, 'bootstrap');
            return true;
        },
    );

    const bootstrapLog = fs.readFileSync(path.join(outDir, 'bootstrap.log'), 'utf8');
    assert.match(bootstrapLog, /bootstrap exploded/);
    assert.match(bootstrapLog, /--app-config/);
    assert.deepEqual(
        adb.calls.pull.map((call) => call.remote),
        [REMOTE_ROW_STATUS, REMOTE_ROW_LOG, REMOTE_ROW_CHECK],
    );
    for (const [name, content] of Object.entries(row)) {
        assert.equal(fs.readFileSync(path.join(outDir, name), 'utf8'), content, name);
    }
    const summary = summaryOf(outDir);
    assert.equal(summary.phases.find((phase) => phase.name === 'install').status, 'skipped');
    const removals = adb.calls.shell
        .filter((call) => call.args[0] === 'rm')
        .map((call) => call.args[2]);
    assert.ok(removals.includes(REMOTE_APK));
    assert.ok(removals.includes(REMOTE_APP_CONFIG));
    assert.equal(removals.includes(REMOTE_ROW_STATUS), false, 'row files are not deleted');
    assert.equal(removals.includes(REMOTE_ROW_LOG), false, 'row files are not deleted');
    assert.equal(removals.includes(REMOTE_ROW_CHECK), false, 'row files are not deleted');
});

test('refuses more than one online device without a serial', async (t) => {
    const { apk, outDir } = fixture(t);
    const adb = createFakeAdb({
        deviceOutput: 'List of devices attached\nA\tdevice\nB\tdevice\n',
    });
    const config = { apk, timeouts: TIMEOUTS };
    await assert.rejects(
        runInstaller({ config, adb, outDir, log: () => {} }),
        /more than one online adb device/,
    );
});
