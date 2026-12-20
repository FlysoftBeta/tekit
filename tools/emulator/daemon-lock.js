'use strict';

const { performance } = require('node:perf_hooks');
const { setTimeout: delay } = require('node:timers/promises');

const fixtureApk = '/data/local/tmp/tekit-daemon-lock-smoke.apk';
const holderLog = '/data/local/tmp/tekit-daemon-lock-holder.stdout';
const installedApkPath = /^\/data\/app\/app\.tekit-[A-Za-z0-9_-]+={0,2}\/base\.apk$/;
const productVersionPattern = /^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/;
const baselineProductVersion = '0.0.1';
const setupVerified = 'DAEMON_LOCK_SETUP_VERIFIED';
const ready = 'DAEMON_LOCK_READY';
const cleanup = 'DAEMON_LOCK_CLEANUP';
const yielded = 'DAEMON_LOCK_YIELDED';
const acquired = 'DAEMON_LOCK_ACQUIRED';

function fixtureCommand(role, installedApk) {
    const classpath = installedApk ? `${installedApk}:${fixtureApk}` : fixtureApk;
    return `su 1000 /system/bin/env CLASSPATH=${classpath}` +
        ` /system/bin/app_process /system/bin app.tekit.daemon.DaemonLockSmokeMain ${role}`;
}

function versionMarker(productVersion) {
    return `DAEMON_LOCK_VERSION productVersion=${productVersion} name=tekit code=110`;
}

function requireInstalledApk(apk, label) {
    if (typeof apk !== 'string' || !installedApkPath.test(apk)) {
        throw new Error(`${label} must be an installed app.tekit base.apk path on Android 9`);
    }
}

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

async function waitForHolder(adb, holderExited, holderCheck) {
    const deadline = performance.now() + 10_000;
    while (true) {
        const remaining = Math.ceil(deadline - performance.now());
        if (remaining < 1) break;
        const probe = async () => adb([
            'shell', '-T', `if [ -f ${holderLog} ]; then cat ${holderLog}; fi`,
        ], Math.min(3_000, remaining));
        const result = await Promise.race([holderExited, probe()]);
        requireSuccess('Daemon lock holder readiness check', result);
        if (result.stdout.split(/\r*\n/).includes(ready)) {
            requireMarkers('Daemon lock holder readiness check', result, [holderCheck, ready]);
            return;
        }
        await Promise.race([holderExited, delay(Math.max(0, Math.min(100, deadline - performance.now())))]);
    }
    throw new Error(`Timed out waiting for ${ready} from the Daemon lock holder`);
}

async function runLockSmoke(adb, testApk, update) {
    requireSuccess('Daemon lock test APK push', await adb(['push', testApk, fixtureApk], 30_000));

    // The runner collects ADB output on exit. Read the holder's stdout file while it is running.
    const holderCommand = fixtureCommand(update ? 'update-holder' : 'holder', update?.beforePath);
    const holder = adb(['shell', '-T', [
        `${holderCommand} > ${holderLog}`,
        'status=$?',
        `cat ${holderLog}`,
        'exit "$status"',
    ].join('\n')], update ? 80_000 : 35_000);
    const holderExited = holder.then((result) => {
        requireSuccess('Daemon lock holder', result);
        throw new Error(`Daemon lock holder exited before the successor could start\n${result.stdout}${result.stderr}`.trimEnd());
    });
    const holderCheck = update ? versionMarker(baselineProductVersion) : setupVerified;
    await waitForHolder(adb, holderExited, holderCheck);

    const holderMarkers = [holderCheck, ready, cleanup, yielded];
    const successorMarkers = [acquired];
    let successorCommand = fixtureCommand('successor');
    if (update) {
        const afterPath = await Promise.race([holderExited, update.replaceApk()]);
        requireInstalledApk(afterPath, 'Replacement APK path');
        if (afterPath === update.beforePath) throw new Error('APK replacement did not change the installed path');
        successorCommand = fixtureCommand('update-successor', afterPath);
        successorMarkers.unshift(versionMarker(update.expectedProductVersion));
    }

    const successor = adb(['shell', '-T', successorCommand], 15_000);
    await Promise.all([
        holder.then((result) => requireMarkers('Daemon lock holder', result, holderMarkers)),
        successor.then((result) => requireMarkers('Daemon lock successor', result, successorMarkers)),
    ]);
}

async function runDaemonLockSmoke(adb, testApk) {
    await runLockSmoke(adb, testApk);
}

async function runUpdateLockSmoke(adb, testApk, beforePath, replaceApk, expectedProductVersion) {
    requireInstalledApk(beforePath, 'Baseline APK path');
    if (typeof expectedProductVersion !== 'string' || !productVersionPattern.test(expectedProductVersion) ||
        expectedProductVersion === baselineProductVersion) {
        throw new Error('Expected a product version that differs from the baseline 0.0.1');
    }
    await runLockSmoke(adb, testApk, { beforePath, replaceApk, expectedProductVersion });
}

module.exports = { runDaemonLockSmoke, runUpdateLockSmoke };
