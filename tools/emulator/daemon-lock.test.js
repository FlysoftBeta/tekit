'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const { runDaemonLockSmoke, runUpdateLockSmoke } = require('./daemon-lock');

const testApk = 'fixed input & test/daemon-debug-androidTest.apk';
const fixtureApk = '/data/local/tmp/tekit-daemon-lock-smoke.apk';
const holderLog = '/data/local/tmp/tekit-daemon-lock-holder.stdout';
const fixtureCommand = 'su 1000 /system/bin/env' +
    ` CLASSPATH=${fixtureApk} /system/bin/app_process /system/bin app.tekit.daemon.DaemonLockSmokeMain`;
const holderCommand = `${fixtureCommand} holder > ${holderLog}\nstatus=$?\ncat ${holderLog}\nexit "$status"`;
const probeCommand = `if [ -f ${holderLog} ]; then cat ${holderLog}; fi`;
const successorCommand = `${fixtureCommand} successor`;
const setupVerified = 'DAEMON_LOCK_SETUP_VERIFIED';
const ready = 'DAEMON_LOCK_READY';
const cleanup = 'DAEMON_LOCK_CLEANUP';
const yielded = 'DAEMON_LOCK_YIELDED';
const acquired = 'DAEMON_LOCK_ACQUIRED';
const beforePath = '/data/app/app.tekit-abc-_0123456789defghijk==/base.apk';
const afterPath = '/data/app/app.tekit-xyz-_0123456789defghijk==/base.apk';
const versionBefore = 'DAEMON_LOCK_VERSION productVersion=0.0.1 name=tekit code=110';
const versionAfter = 'DAEMON_LOCK_VERSION productVersion=3.0.0 name=tekit code=110';
const updateHolderCommand = holderCommand.replace(`CLASSPATH=${fixtureApk}`, `CLASSPATH=${beforePath}:${fixtureApk}`)
    .replace(' holder >', ' update-holder >');
const updateSuccessorCommand = successorCommand.replace(`CLASSPATH=${fixtureApk}`, `CLASSPATH=${afterPath}:${fixtureApk}`)
    .replace(' successor', ' update-successor');

function result(stdout = '', code = 0, stderr = '') {
    return { code, stdout, stderr };
}

function lockFixture({
    update = false,
    probes = [`${update ? versionBefore : setupVerified}\r\r\n${ready}\r\r\n`],
    holderResult = result(`${probes.at(-1)}${cleanup}\r\r\n${yielded}\r\r\n`),
    successorResult = result(update ? `${versionAfter}\n${acquired}\n` : `${acquired}\n`),
    prematureExit = false,
} = {}) {
    const calls = [];
    let probeIndex = 0;
    let finishHolder;
    let rejectHolder;
    const adb = async (args, timeout) => {
        assert.ok(timeout > 0 && timeout <= (update ? 80_000 : 35_000));
        if (args[0] === 'push') {
            assert.deepEqual(args, ['push', testApk, fixtureApk]);
            calls.push('push');
            return result();
        }
        assert.deepEqual(args.slice(0, 2), ['shell', '-T']);
        assert.equal(args.length, 3);
        switch (args[2]) {
            case update ? updateHolderCommand : holderCommand:
                calls.push('holder');
                if (update) assert.ok(timeout > 60_000);
                if (prematureExit) return holderResult;
                return new Promise((resolve, reject) => {
                    finishHolder = resolve;
                    rejectHolder = reject;
                });
            case probeCommand:
                calls.push('probe');
                assert.ok(timeout <= 3_000);
                assert.ok(probeIndex < probes.length, 'Unexpected readiness probe');
                return result(probes[probeIndex++]);
            case update ? updateSuccessorCommand : successorCommand:
                calls.push('successor');
                finishHolder(holderResult);
                return successorResult;
            default:
                assert.fail(`Unexpected guest command ${args[2]}`);
        }
    };
    return { adb, calls, failHolder: (failure) => rejectHolder(failure) };
}

test('starts the system-UID successor only after observing an exact holder readiness marker', async () => {
    const { adb, calls } = lockFixture({
        probes: [`${ready}_unexpected\n`, `diagnostic\r\r\n${setupVerified}\r\r\n${ready}\r\r\n`],
    });
    await runDaemonLockSmoke(adb, testApk);
    assert.deepEqual(calls, ['push', 'holder', 'probe', 'probe', 'successor']);
});

test('requires the setup dispatch check before starting the lock successor', async () => {
    for (const probe of [`${ready}\n`, `${ready}\n${setupVerified}\n`, `${setupVerified}\n${setupVerified}\n${ready}\n`]) {
        const { adb, calls } = lockFixture({ probes: [probe] });
        await assert.rejects(runDaemonLockSmoke(adb, testApk), /readiness check did not report DAEMON_LOCK_SETUP_VERIFIED/);
        assert.ok(!calls.includes('successor'));
    }
});

test('requires both app_process invocations to exit successfully even if their markers appear', async () => {
    const holder = lockFixture({ holderResult: result(`${setupVerified}\n${ready}\n${cleanup}\n${yielded}\n`, 1, 'holder failed') });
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
        const holder = lockFixture({ holderResult: result(`${setupVerified}\n${holderOutput}`) });
        await assert.rejects(runDaemonLockSmoke(holder.adb, testApk), /holder did not report .*DAEMON_LOCK_YIELDED/);
    }
    const missingSetup = lockFixture({ holderResult: result(`${ready}\n${cleanup}\n${yielded}\n`) });
    await assert.rejects(runDaemonLockSmoke(missingSetup.adb, testApk), /holder did not report DAEMON_LOCK_SETUP_VERIFIED/);
    const successor = lockFixture({ successorResult: result(`${acquired}_unexpected\n`) });
    await assert.rejects(runDaemonLockSmoke(successor.adb, testApk), /successor did not report DAEMON_LOCK_ACQUIRED/);
});

test('loads Daemon code from each installed APK and replaces the APK after baseline readiness', async () => {
    const { adb, calls } = lockFixture({ update: true });
    await runUpdateLockSmoke(adb, testApk, beforePath, async () => {
        calls.push('replace');
        return afterPath;
    }, '3.0.0');
    assert.deepEqual(calls, ['push', 'holder', 'probe', 'replace', 'successor']);
});

test('rejects malformed baseline and replacement paths before interpolating them into shell commands', async () => {
    for (const invalidPath of [
        '/data/app/app.tekit.other-test/base.apk',
        '/data/app/app.tekit-test/split_config.apk',
        '/data/app/app.tekit-$(id)/base.apk',
        `${afterPath}\n`,
        '',
    ]) {
        const { adb, calls } = lockFixture({ update: true });
        const replaceApk = () => assert.fail('Unexpected APK replacement');
        await assert.rejects(runUpdateLockSmoke(adb, testApk, invalidPath, replaceApk, '3.0.0'), /Baseline APK path/);
        assert.deepEqual(calls, []);
        await assert.rejects(runUpdateLockSmoke(adb, testApk, beforePath, () => invalidPath, '3.0.0'), /Replacement APK path/);
        assert.deepEqual(calls, ['push', 'holder', 'probe']);
    }
    const { adb, calls } = lockFixture({ update: true });
    await assert.rejects(runUpdateLockSmoke(adb, testApk, beforePath, () => beforePath, '3.0.0'), /did not change/);
    assert.deepEqual(calls, ['push', 'holder', 'probe']);
});

test('requires exactly the baseline version before replacing the APK', async () => {
    for (const output of [`${ready}\n`, `${ready}\n${versionBefore}\n`, `${versionAfter}\n${ready}\n`]) {
        const { adb, calls } = lockFixture({ update: true, probes: [output] });
        const replaceApk = () => assert.fail('Unexpected APK replacement');
        await assert.rejects(runUpdateLockSmoke(adb, testApk, beforePath, replaceApk, '3.0.0'), /readiness check did not report/);
        assert.deepEqual(calls, ['push', 'holder', 'probe']);
    }
});

test('requires the successor product version and the fixed Android version fields', async () => {
    for (const marker of [
        versionBefore,
        versionAfter.replace('code=110', 'code=111'),
        versionAfter.replace('name=tekit', 'name=3.0.0'),
        `${versionAfter}\n${versionAfter}`,
    ]) {
        const { adb } = lockFixture({ update: true, successorResult: result(`${marker}\n${acquired}\n`) });
        await assert.rejects(runUpdateLockSmoke(adb, testApk, beforePath, () => afterPath, '3.0.0'),
            /successor did not report DAEMON_LOCK_VERSION productVersion=3.0.0 name=tekit code=110/);
    }
});

test('propagates replacement failure while safely observing the pending holder', async () => {
    const { adb, calls, failHolder } = lockFixture({ update: true });
    const installFailure = new Error('install failed');
    const replaceApk = async () => {
        calls.push('replace');
        throw installFailure;
    };
    await assert.rejects(runUpdateLockSmoke(adb, testApk, beforePath, replaceApk, '3.0.0'), installFailure);
    failHolder(new Error('holder ADB connection closed'));
    assert.deepEqual(calls, ['push', 'holder', 'probe', 'replace']);
});
