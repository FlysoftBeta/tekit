'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const { runDaemonLockSmoke } = require('./daemon-lock');

const testApk = 'fixed input & test/daemon-debug-androidTest.apk';
const fixtureApk = '/data/local/tmp/tekit-daemon-lock-smoke.apk';
const holderLog = '/data/local/tmp/tekit-daemon-lock-holder.stdout';
const fixtureCommand = 'su 1000 /system/bin/env' +
    ` CLASSPATH=${fixtureApk} /system/bin/app_process /system/bin app.tekit.daemon.DaemonLockSmokeMain`;
const holderCommand = `${fixtureCommand} holder > ${holderLog}\nstatus=$?\ncat ${holderLog}\nexit "$status"`;
const probeCommand = `if [ -f ${holderLog} ]; then cat ${holderLog}; fi`;
const successorCommand = `${fixtureCommand} successor`;
const ready = 'DAEMON_LOCK_READY';
const cleanup = 'DAEMON_LOCK_CLEANUP';
const yielded = 'DAEMON_LOCK_YIELDED';
const acquired = 'DAEMON_LOCK_ACQUIRED';

function result(stdout = '', code = 0, stderr = '') {
    return { code, stdout, stderr };
}

function lockFixture({
    probes = [`${ready}\r\r\n`],
    holderResult = result(`${ready}\r\r\n${cleanup}\r\r\n${yielded}\r\r\n`),
    successorResult = result(`${acquired}\n`),
    prematureExit = false,
} = {}) {
    const calls = [];
    let probeIndex = 0;
    let finishHolder;
    const adb = async (args, timeout) => {
        assert.ok(timeout > 0 && timeout <= 35_000);
        if (args[0] === 'push') {
            assert.deepEqual(args, ['push', testApk, fixtureApk]);
            calls.push('push');
            return result();
        }
        assert.deepEqual(args.slice(0, 2), ['shell', '-T']);
        assert.equal(args.length, 3);
        switch (args[2]) {
            case holderCommand:
                calls.push('holder');
                return prematureExit ? holderResult : new Promise((resolve) => { finishHolder = resolve; });
            case probeCommand:
                calls.push('probe');
                assert.ok(timeout <= 3_000);
                assert.ok(probeIndex < probes.length, 'Unexpected readiness probe');
                return result(probes[probeIndex++]);
            case successorCommand:
                calls.push('successor');
                finishHolder(holderResult);
                return successorResult;
            default:
                assert.fail(`Unexpected guest command ${args[2]}`);
        }
    };
    return { adb, calls };
}

test('starts the system-UID successor only after observing an exact holder readiness marker', async () => {
    const { adb, calls } = lockFixture({
        probes: [`${ready}_unexpected\n`, `diagnostic\r\r\n${ready}\r\r\n`],
    });
    await runDaemonLockSmoke(adb, testApk);
    assert.deepEqual(calls, ['push', 'holder', 'probe', 'probe', 'successor']);
});

test('requires both app_process invocations to exit successfully even if their markers appear', async () => {
    const holder = lockFixture({ holderResult: result(`${ready}\n${cleanup}\n${yielded}\n`, 1, 'holder failed') });
    await assert.rejects(runDaemonLockSmoke(holder.adb, testApk), /holder exited with 1[\s\S]*holder failed/);
    const successor = lockFixture({ successorResult: result(`${acquired}\n`, 1, 'successor failed') });
    await assert.rejects(runDaemonLockSmoke(successor.adb, testApk), /successor exited with 1[\s\S]*successor failed/);
});

test('stops before starting the successor when the holder exits before readiness', async () => {
    const { adb, calls } = lockFixture({
        probes: [''],
        prematureExit: true,
        holderResult: result('', 1, 'holder could not bind'),
    });
    await assert.rejects(runDaemonLockSmoke(adb, testApk), /holder exited with 1[\s\S]*could not bind/);
    assert.ok(!calls.includes('successor'));
});

test('requires one cleanup between readiness and yield, and exact successor acquisition', async () => {
    for (const holderOutput of [
        `${cleanup}\n${yielded}\n`,
        `${ready}\n${cleanup}\n`,
        `${ready}\n${yielded}\n`,
        `${ready}\n${yielded}\n${cleanup}\n`,
        `${ready}\n${cleanup}\n${cleanup}\n${yielded}\n`,
    ]) {
        const holder = lockFixture({ holderResult: result(holderOutput) });
        await assert.rejects(runDaemonLockSmoke(holder.adb, testApk), /holder did not report .*DAEMON_LOCK_YIELDED/);
    }
    const successor = lockFixture({ successorResult: result(`${acquired}_unexpected\n`) });
    await assert.rejects(runDaemonLockSmoke(successor.adb, testApk), /successor did not report DAEMON_LOCK_ACQUIRED/);
});
