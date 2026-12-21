'use strict';

function baselineDaemonPid(stdout) {
    const lines = stdout.split(/\r*\n/);
    const dispatch = lines.filter(line => line === 'INSTRUMENTATION_STATUS: tekitPrimaryUpdate=real-dispatching');
    const pidPrefix = 'INSTRUMENTATION_STATUS: tekitPreviousDaemonPid=';
    const pidLines = lines.filter(line => line.startsWith(pidPrefix));
    const pid = pidLines.length === 1 && pidLines[0].slice(pidPrefix.length);
    if (dispatch.length !== 1 || !pid || !/^[1-9]\d*$/.test(pid)) {
        throw new Error(`The Primary did not report dispatch through the baseline Daemon\n${stdout}`.trimEnd());
    }
    return pid;
}

function requireUpdateDispatched(result, requireInstrumentationReports) {
    const { code, stdout, stderr } = result;
    if (code !== 0) throw new Error(`Real Primary update instrumentation exited with ${code}\n${stdout}${stderr}`);
    const baselinePid = baselineDaemonPid(stdout);
    // Android 9 ends an instrumented process when PackageManager replaces its APK.
    // The host still requires a changed installed path and a separate candidate verification below.
    const lines = stdout.split(/\r*\n/);
    const finish = lines.filter(line => line.startsWith('INSTRUMENTATION_CODE:'));
    const reason = lines.filter(line => /^INSTRUMENTATION_RESULT: (shortMsg|longMsg)=/.test(line));
    const replaced = finish.length === 1 && finish[0] === 'INSTRUMENTATION_CODE: 0' &&
        reason.length === 1 && reason[0] === 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.' &&
        !lines.some(line => /^(INSTRUMENTATION_(FAILED|ABORTED):|INSTRUMENTATION_STATUS_CODE: -)/.test(line));
    if (!replaced) {
        requireInstrumentationReports(stdout, 'Real Primary update', ['tekitPrimaryUpdate=real-dispatched']);
    }
    return baselinePid;
}

async function runRealPrimaryUpdateSmoke(adb, {
    profileUser, testTimeout, installedBasePath, instrument, requireInstrumentationReports,
}) {
    const beforePath = await installedBasePath();
    const daemon = adb([
        'shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${beforePath}`,
        '/system/bin/app_process', '/system/bin', 'app.tekit.daemon.DaemonMain', 'daemon', profileUser,
    ], 2 * testTimeout + 30_000).then(({ code, stdout, stderr }) => {
        if (code !== 0) throw new Error(`Baseline Daemon exited with ${code}\n${stdout}${stderr}`);
    });

    const update = async () => {
        const baselinePid = requireUpdateDispatched(await instrument('real-stage'), requireInstrumentationReports);
        if (await installedBasePath() === beforePath) {
            throw new Error('The real Primary update did not replace the installed APK path');
        }
        const result = await instrument('real-verify', baselinePid);
        if (result.code !== 0) {
            throw new Error(`Real Primary update verification exited with ${result.code}\n${result.stdout}${result.stderr}`);
        }
        requireInstrumentationReports(result.stdout, 'Real Primary update verification', ['tekitPrimaryUpdate=real-verified']);
    };

    await Promise.all([daemon, update()]);
}

module.exports = { runRealPrimaryUpdateSmoke };
