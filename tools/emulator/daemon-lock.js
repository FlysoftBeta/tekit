'use strict';

const { performance } = require('node:perf_hooks');
const { setTimeout: delay } = require('node:timers/promises');

const fixtureApk = '/data/local/tmp/tekit-daemon-lock-smoke.apk';
const holderLog = '/data/local/tmp/tekit-daemon-lock-holder.stdout';
const runFixture = 'su 1000 /system/bin/env' +
    ` CLASSPATH=${fixtureApk} /system/bin/app_process /system/bin app.tekit.daemon.DaemonLockSmokeMain`;
const ready = 'DAEMON_LOCK_READY';
const cleanup = 'DAEMON_LOCK_CLEANUP';
const yielded = 'DAEMON_LOCK_YIELDED';
const acquired = 'DAEMON_LOCK_ACQUIRED';

function requireSuccess(label, { code, stdout, stderr }) {
    if (code !== 0) {
        throw new Error(`${label} exited with ${code}\n${stdout}${stderr}`.trimEnd());
    }
}

function requireMarkers(label, result, expected) {
    requireSuccess(label, result);
    const markers = result.stdout.split(/\r*\n/).filter((line) => line.startsWith('DAEMON_LOCK_'));
    if (markers.length !== expected.length || markers.some((marker, index) => marker !== expected[index])) {
        throw new Error(`${label} did not report ${expected.join(', ')} in order\n${result.stdout}${result.stderr}`.trimEnd());
    }
}

async function waitForHolder(adb, holderExited) {
    const deadline = performance.now() + 10_000;
    while (true) {
        const remaining = Math.ceil(deadline - performance.now());
        if (remaining < 1) break;
        const probe = async () => adb([
            'shell', '-T', `if [ -f ${holderLog} ]; then cat ${holderLog}; fi`,
        ], Math.min(3_000, remaining));
        const result = await Promise.race([holderExited, probe()]);
        requireSuccess('Daemon lock holder readiness check', result);
        if (result.stdout.split(/\r*\n/).includes(ready)) return;
        await Promise.race([holderExited, delay(Math.max(0, Math.min(100, deadline - performance.now())))]);
    }
    throw new Error(`Timed out waiting for ${ready} from the Daemon lock holder`);
}

async function runDaemonLockSmoke(adb, testApk) {
    requireSuccess('Daemon lock test APK push', await adb(['push', testApk, fixtureApk], 30_000));

    // The runner collects ADB output on exit. Read the holder's stdout file while it is running.
    const holder = adb(['shell', '-T', [
        `${runFixture} holder > ${holderLog}`,
        'status=$?',
        `cat ${holderLog}`,
        'exit "$status"',
    ].join('\n')], 35_000);
    const holderExited = holder.then((result) => {
        requireSuccess('Daemon lock holder', result);
        throw new Error(`Daemon lock holder exited before the successor could start\n${result.stdout}${result.stderr}`.trimEnd());
    });
    await waitForHolder(adb, holderExited);

    const successor = adb(['shell', '-T', `${runFixture} successor`], 15_000);
    await Promise.all([
        holder.then((result) => requireMarkers('Daemon lock holder', result, [ready, cleanup, yielded])),
        successor.then((result) => requireMarkers('Daemon lock successor', result, [acquired])),
    ]);
}

module.exports = { runDaemonLockSmoke };
