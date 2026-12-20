'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {
    adbLines, crossProfileInstrumentationArguments, emulatorArguments, instrumentationCount, parseOptions,
    profileInstallInstrumentationArguments, requireProfileInstallInstrumentationSuccess,
    requireCrossProfileInstrumentationSuccess, requireLockedPreflightSuccess, requireManagedProfileSuccess,
    requireNoMainUserTestPackages, requireOnlyMainUser,
} = require('./run');

test('parses Windows emulator console replies without changing the AVD name', () => {
    for (const newline of ['\n', '\r\n', '\r\r\n']) {
        assert.deepEqual(adbLines('tekit28_test' + newline + 'OK'), ['tekit28_test', 'OK']);
    }
});

const api28 = ['--avd', 'tekit28_test'];
const runner = 'app.tekit.daemon.test/androidx.test.runner.AndroidJUnitRunner';
const instrumentation = ['--test-apk', 'daemon-debug-androidTest.apk', '--runner', runner];
const managed = ['--managed-profile-smoke', '--target-apk', 'app-debug.apk'];
const appTestApk = ['--test-apk', 'app-debug-androidTest.apk'];

test('requires an explicitly selected test AVD and mode', () => {
    assert.throws(() => parseOptions(['--smoke']), /--avd/);
    assert.throws(() => parseOptions(['--avd', 'other', '--smoke']), /--avd/);
    assert.throws(() => parseOptions(api28), /--test-apk and --runner/);
    assert.throws(() => parseOptions([...api28, '--smoke', ...instrumentation]), /cannot be combined/);
    assert.equal(parseOptions([...api28, '--smoke']).api, '28');
    assert.equal(parseOptions(['--avd', 'tekit36', '--smoke']).api, '36');
});

test('accepts self-targeting instrumentation and an optional separate target', () => {
    assert.equal(parseOptions([...api28, ...instrumentation]).targetApk, undefined);
    const options = parseOptions([...api28, ...instrumentation, '--target-apk', 'target APK.apk']);
    assert.equal(options.targetApk, 'target APK.apk');
    assert.equal(options.testApk, 'daemon-debug-androidTest.apk');
    assert.equal(options.runner, runner);
    assert.throws(() => parseOptions([...api28, '--test-apk', 'test.apk', '--runner', 'x/y;id']), /component/);
    assert.throws(() => parseOptions([...api28, ...instrumentation, '--target-apk=']), /nonempty/);
});

test('requires the Android 9 test AVD and a dedicated APK for the managed profile test', () => {
    const options = parseOptions([...api28, ...managed]);
    assert.equal(options.managedProfileSmoke, true);
    assert.equal(options.targetApk, 'app-debug.apk');
    const sharing = parseOptions([...api28, ...managed, ...appTestApk]);
    assert.equal(sharing.testApk, 'app-debug-androidTest.apk');
    assert.equal(parseOptions([...api28, '--smoke']).managedProfileSmoke, false);
    assert.throws(() => parseOptions(['--avd', 'tekit36', ...managed]), /requires tekit28_test/);
    assert.throws(() => parseOptions([...api28, '--managed-profile-smoke']), /requires --target-apk/);
    assert.throws(() => parseOptions([...api28, ...managed, '--smoke']), /cannot be combined/);
    assert.throws(() => parseOptions([...api28, ...managed, ...instrumentation]), /own instrumentation runner/);
});

test('allows the locked deployment preflight only in Android 9 managed profile smoke with the target APK', () => {
    const flag = '--locked-preflight';
    const args = [...api28, ...managed, flag];
    assert.equal(parseOptions([...api28, ...managed]).lockedPreflight, false);
    assert.equal(parseOptions(args).lockedPreflight, true);
    assert.throws(() => parseOptions([...api28, '--smoke', flag]), /requires --managed-profile-smoke/);
    assert.throws(() => parseOptions([...api28, ...instrumentation, flag]), /requires --managed-profile-smoke/);
    assert.throws(() => parseOptions([...api28, '--managed-profile-smoke', flag]), /with --target-apk/);
    assert.throws(() => parseOptions(['--avd', 'tekit36', ...managed, flag]), /requires tekit28_test/);
    assert.throws(() => parseOptions([...args, ...appTestApk]), /cannot be combined with --test-apk/);
    assert.throws(() => parseOptions([...args, '--smoke']), /--smoke cannot be combined/);
    assert.throws(() => parseOptions([...args, '--runner', runner]), /own instrumentation runner/);
    for (const variant of [
        ['--vpn-smoke'], ['--blocked-install-apk', 'fixture.apk'], ['--confirmed-install-apk', 'fixture.apk'],
    ]) {
        assert.throws(() => parseOptions([...args, ...variant]), new RegExp(`cannot be combined with ${variant[0]}`));
    }
});

test('allows VPN smoke only on Android 9 with both managed profile APKs', () => {
    assert.equal(parseOptions([...api28, ...managed, ...appTestApk, '--vpn-smoke']).vpnSmoke, true);
    assert.throws(() => parseOptions([...api28, '--smoke', '--vpn-smoke']), /--managed-profile-smoke/);
    assert.throws(() => parseOptions([...api28, ...instrumentation, '--vpn-smoke']), /--managed-profile-smoke/);
    assert.throws(() => parseOptions([...api28, ...managed, '--vpn-smoke']), /--test-apk/);
    assert.throws(() => parseOptions([
        ...api28, '--managed-profile-smoke', ...appTestApk, '--vpn-smoke',
    ]), /--target-apk/);
    assert.throws(() => parseOptions([
        '--avd', 'tekit36', ...managed, ...appTestApk, '--vpn-smoke',
    ]), /requires tekit28_test/);
});

for (const [flag, option] of [
    ['--blocked-install-apk', 'blockedInstallApk'],
    ['--confirmed-install-apk', 'confirmedInstallApk'],
]) {
    test(`allows ${flag} only on Android 9 with both managed profile APKs`, () => {
        const fixture = [flag, 'install fixture.apk'];
        const args = [...api28, ...managed, ...appTestApk];
        assert.equal(parseOptions(args)[option], undefined);
        assert.equal(parseOptions([...args, ...fixture])[option], 'install fixture.apk');
        assert.throws(() => parseOptions([...args, '--vpn-smoke', ...fixture]), /cannot be combined with --vpn-smoke/);
        assert.throws(() => parseOptions([...args, `${flag}=`]), /requires a nonempty value/);
        assert.throws(() => parseOptions([...api28, '--smoke', ...fixture]), /--managed-profile-smoke/);
        assert.throws(() => parseOptions([...api28, ...instrumentation, ...fixture]), /--managed-profile-smoke/);
        assert.throws(() => parseOptions([...api28, ...managed, ...fixture]), /--test-apk/);
        assert.throws(() => parseOptions([
            ...api28, '--managed-profile-smoke', ...appTestApk, ...fixture,
        ]), /--target-apk/);
        assert.throws(() => parseOptions([
            '--avd', 'tekit36', ...managed, ...appTestApk, ...fixture,
        ]), /requires tekit28_test/);
    });
}

test('rejects combining the blocked and confirmed install checks', () => {
    assert.throws(() => parseOptions([
        ...api28, ...managed, ...appTestApk, '--blocked-install-apk', 'fixture.apk', '--confirmed-install-apk', 'fixture.apk',
    ]), /--confirmed-install-apk cannot be combined with --blocked-install-apk/);
});

test('passes only the selected smoke check to cross-profile instrumentation', () => {
    const sharingArgs = [...api28, ...managed, ...appTestApk];
    const start = ['shell', 'am', 'instrument', '--user', '0', '-w', '-r', '-e', 'managedProfileUser', '10'];
    const target = [
        '-e', 'class', 'app.tekit.sharing.CrossProfileStatusSharingInstrumentedTest',
        'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
    ];
    assert.deepEqual(crossProfileInstrumentationArguments('10', parseOptions(sharingArgs).vpnSmoke), [
        ...start, '-e', 'profileAvailabilitySmoke', 'true', ...target,
    ]);
    assert.deepEqual(crossProfileInstrumentationArguments('10', parseOptions([...sharingArgs, '--vpn-smoke']).vpnSmoke), [
        ...start, '-e', 'vpnSmoke', 'true', ...target,
    ]);
});

test('runs the selected install instrumentation in the verified profile user', () => {
    for (const [confirmed, mode] of [[false, 'true'], [true, 'confirmed']]) {
        assert.deepEqual(profileInstallInstrumentationArguments('11', confirmed), [
            'shell', 'am', 'instrument', '--user', '11', '-w', '-r', '-e', 'managedProfileUser', '11',
            '-e', 'profileInstallSmoke', mode, '-e', 'class', 'app.tekit.primary.apps.ProfileInstallInstrumentedTest',
            'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
        ]);
    }
});

test('requires the fresh emulator user inventory to contain only user 0', () => {
    const main = 'Users:\r\r\n\tUserInfo{0:Owner:13} running';
    assert.doesNotThrow(() => requireOnlyMainUser(main));
    assert.throws(() => requireOnlyMainUser(`${main}\r\n\tUserInfo{10:Work:30}`), /only Android user 0/);
    assert.throws(() => requireOnlyMainUser(main.replace('{0:', '{10:')), /only Android user 0/);
    assert.throws(() => requireOnlyMainUser('Error: unable to get users'), /only Android user 0/);
});

test('requires one exact locked rejection marker and no deployment success reports', () => {
    const marker = 'MANAGED_PROFILE_LOCKED_OK user=0';
    assert.doesNotThrow(() => requireLockedPreflightSuccess(`diagnostic\r\r\n${marker}\r\r\n`, 'shell warning\n'));
    for (const output of ['', marker.replace('user=0', 'user=10'), `${marker} extra`, ` ${marker}`]) {
        assert.throws(() => requireLockedPreflightSuccess(output, ''), /locked deployment preflight/);
    }
    assert.throws(() => requireLockedPreflightSuccess('', marker), /locked deployment preflight/);
    for (const extra of [
        marker,
        ` ${marker}`,
        `${marker} extra`,
        'tekit-adb: primary-ready user=10 versionCode=110',
        'MANAGED_PROFILE_RELAUNCH_OK user=10',
        'MANAGED_PROFILE_REINSTALL_OK user=10',
        'MANAGED_PROFILE_SMOKE_OK user=10 retained=11 primaryVersionCode=110',
    ]) {
        assert.throws(() => requireLockedPreflightSuccess(`${marker}\n${extra}\n`, ''), /locked deployment preflight/);
        assert.throws(() => requireLockedPreflightSuccess(marker, extra), /locked deployment preflight/);
    }
});

test('checks the Main User inventory for exact Primary and fixture package names', () => {
    const systemPackages = 'package:com.android.settings\r\r\npackage:android\r\r\n';
    assert.doesNotThrow(() => requireNoMainUserTestPackages(systemPackages));
    assert.doesNotThrow(() => requireNoMainUserTestPackages(`${systemPackages}package:app.tekit.fixture.extra`));
    assert.throws(() => requireNoMainUserTestPackages(`${systemPackages}package:app.tekit`),
        /app\.tekit is installed for Main User/);
    assert.throws(() => requireNoMainUserTestPackages(`${systemPackages}package:app.tekit.fixture`),
        /app\.tekit\.fixture is installed for Main User/);
    assert.throws(() => requireNoMainUserTestPackages('Error: unable to list packages'), /Could not read/);
});

test('requires the same Primary user for the warm launch and the reinstall before completion', () => {
    const ready = 'tekit-adb: primary-ready user=10 versionCode=110';
    const launch = 'MANAGED_PROFILE_RELAUNCH_OK user=10';
    const reinstall = 'MANAGED_PROFILE_REINSTALL_OK user=10';
    const report = 'MANAGED_PROFILE_SMOKE_OK user=10 retained=8 primaryVersionCode=110';
    const verify = (...lines) => requireManagedProfileSuccess(lines.join('\r\r\n'), true);
    assert.equal(verify(ready, launch, ready, reinstall, report), '10');
    assert.throws(() => verify(ready, launch, reinstall, report), /deployment receipts/);
    assert.throws(() => verify(ready, launch, ready.replace('=110', '=111'), reinstall, report), /deployment receipts/);
    assert.throws(() => verify(ready, ready, reinstall, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, launch, ready, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, launch.replace('=10', '=11'), ready, reinstall, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, ready, launch, reinstall, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, launch, ready, report, reinstall), /relaunch and reinstall/);
});

test('requires one verified managed profile and Primary version from the device', () => {
    const report = 'MANAGED_PROFILE_SMOKE_OK user=10 retained=11 primaryVersionCode=110';
    const ready = 'tekit-adb: primary-ready user=10 versionCode=110';
    assert.equal(requireManagedProfileSuccess(`${ready}\r\r\n${report}\r\r\n`), '10');
    assert.throws(() => requireManagedProfileSuccess(report), /deployment receipts/);
    assert.throws(() => requireManagedProfileSuccess(`${report}\n${ready}`), /deployment receipts/);
    assert.throws(() => requireManagedProfileSuccess(`${ready.replace('user=10', 'user=11')}\n${report}`), /deployment receipts/);
    assert.throws(() => requireManagedProfileSuccess(''), /verified profile/);
    assert.throws(() => requireManagedProfileSuccess(`${report}\n${report}\n`), /verified profile/);
    assert.throws(() => requireManagedProfileSuccess(report.replace('user=10', 'user=0')), /verified profile/);
    assert.throws(() => requireManagedProfileSuccess(report.replace('retained=11', 'retained=15')), /verified profile/);
    assert.throws(() => requireManagedProfileSuccess(report.replace(' primaryVersionCode=110', '')), /ready Primary/);
    assert.throws(() => requireManagedProfileSuccess(report.replace('=110', '=0')), /ready Primary/);
    assert.throws(() => requireManagedProfileSuccess(report.replace('=110', '=2147483648')), /ready Primary/);
});

test('accepts only bounded positive integer deadlines', () => {
    for (const value of ['0', '-2', '0.5', 'Infinity', '1801']) {
        assert.throws(() => parseOptions([...api28, '--smoke', `--boot-timeout=${value}`]), /1 to 1800/);
    }
    assert.equal(parseOptions([...api28, '--smoke', '--boot-timeout', '1']).bootTimeout, 1000);
    assert.equal(parseOptions([...api28, ...instrumentation, '--test-timeout', '2']).testTimeout, 2000);
});

test('launches a headless disposable instance at the reserved port', () => {
    assert.deepEqual(emulatorArguments('tekit36', 5562, 36124), [
        '-avd', 'tekit36', '-port', '5562', '-report-console', 'tcp:36124,max=5',
        '-read-only', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'software',
    ]);
});

test('boots Android 9 with its own temporary userdata image', () => {
    assert.deepEqual(emulatorArguments('tekit28_test', 5564, 36124, 'temporary data/userdata-qemu.img'), [
        '-avd', 'tekit28_test', '-port', '5564', '-report-console', 'tcp:36124,max=5',
        '-read-only', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'software',
        '-data', 'temporary data/userdata-qemu.img',
    ]);
});

function status(code, name = 'executes') {
    return [
        'INSTRUMENTATION_STATUS: class=app.tekit.daemon.SomeTest',
        `INSTRUMENTATION_STATUS: test=${name}`,
        `INSTRUMENTATION_STATUS_CODE: ${code}`,
    ].join('\r\n');
}

const summary = 'INSTRUMENTATION_RESULT: stream=\r\n\r\nTime: 0.02\r\n\r\nOK (1 test)\r\n\r\nINSTRUMENTATION_CODE: -1';

test('requires the Companion connection and both cross-profile channels in each scenario', () => {
    const ordinaryOutput = `${status(0)}\r\n${summary}`;
    const vpnReport = 'INSTRUMENTATION_STATUS: tekitVpnSmoke=passed';
    const liveRestart = 'INSTRUMENTATION_STATUS: tekitLiveProfileRestart=passed';
    const profileReport = 'INSTRUMENTATION_STATUS: tekitProfileAvailabilitySmoke=passed';
    const pointerReport = 'INSTRUMENTATION_STATUS: tekitPrimaryPointer=passed';
    assert.throws(() => requireCrossProfileInstrumentationSuccess(ordinaryOutput, false), /tekitProfileAvailabilitySmoke=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(ordinaryOutput, true), /tekitVpnSmoke=passed/);
    const reader = 'INSTRUMENTATION_STATUS: tekitStatusReader=passed';
    const vpnPointer = 'INSTRUMENTATION_STATUS: tekitVpnPointer=passed';
    const notification = 'INSTRUMENTATION_STATUS: tekitStatusNotification=passed';
    const connection = 'INSTRUMENTATION_STATUS: tekitConnectCompanion=passed';
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${profileReport}\r\n${reader}\r\n${ordinaryOutput}`, false), /tekitPrimaryPointer=passed/);
    const commonReports = [reader, vpnPointer, notification, connection].join('\r\n');
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnReport}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitLiveProfileRestart=passed/);
    for (const [vpn, scenario] of [
        [false, `${profileReport}\r\n${pointerReport}`],
        [true, `${vpnReport}\r\n${liveRestart}`],
    ]) {
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${scenario}\r\n${vpnPointer}\r\n${ordinaryOutput}`, vpn),
            /tekitStatusReader=passed/);
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${scenario}\r\n${reader}\r\n${ordinaryOutput}`, vpn),
            /tekitVpnPointer=passed/);
        const reported = `${scenario}\r\r\n${reader}\r\n${vpnPointer}`;
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${reported}\r\n${ordinaryOutput}`, vpn),
            /tekitStatusNotification=passed/);
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${reported}\r\n${notification}\r\n${ordinaryOutput}`, vpn),
            /tekitConnectCompanion=passed/);
        assert.doesNotThrow(() => requireCrossProfileInstrumentationSuccess(
            `${reported}\r\n${notification}\r\n${connection}\r\n${ordinaryOutput}`, vpn));
    }
    assert.throws(() => requireCrossProfileInstrumentationSuccess(`${vpnReport}\r\r\n${ordinaryOutput}`, false),
        /tekitProfileAvailabilitySmoke=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(`${vpnReport}\r\n${summary}`, true), /at least one/);
});

test('requires the install result and the corresponding uninstall or offline UI checks', () => {
    const ordinaryOutput = `${status(0)}\r\n${summary}`;
    for (const [confirmed, result, otherResult] of [
        [false, 'blockedByPolicy', 'confirmedByUser'],
        [true, 'confirmedByUser', 'blockedByPolicy'],
    ]) {
        const expected = `tekitProfileInstall=${result}`;
        const report = `INSTRUMENTATION_STATUS: ${expected}`;
        const otherReport = `INSTRUMENTATION_STATUS: tekitProfileInstall=${otherResult}`;
        assert.throws(() => requireProfileInstallInstrumentationSuccess(ordinaryOutput, confirmed), new RegExp(expected));
        assert.throws(() => requireProfileInstallInstrumentationSuccess(`${otherReport}\r\n${ordinaryOutput}`, confirmed),
            new RegExp(expected));
        const installOnly = `${report}\r\r\n${ordinaryOutput}`;
        const additional = confirmed ? 'tekitProfileUninstall=passed' : 'tekitOfflineUi=passed';
        assert.throws(() => requireProfileInstallInstrumentationSuccess(installOnly, confirmed), new RegExp(additional));
        assert.doesNotThrow(() => requireProfileInstallInstrumentationSuccess(
            `INSTRUMENTATION_STATUS: ${additional}\r\n${installOnly}`, confirmed));
        assert.throws(() => requireProfileInstallInstrumentationSuccess(`${report}\r\n${summary}`, confirmed), /at least one/);
    }
});

test('counts actual passing test completions alongside ignored tests', () => {
    assert.equal(instrumentationCount([
        status(1), status(0), status(-3, 'ignored'), status(-4, 'assumptionFailed'), summary,
    ].join('\r\n')), 1);
});

test('rejects no tests, ignored-only tests, an aborted runner, and an incomplete run', () => {
    assert.throws(() => instrumentationCount(summary.replace('1 test', '0 tests')), /at least one/);
    assert.throws(() => instrumentationCount(`${status(-3)}\r\n${summary}`), /at least one/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\nINSTRUMENTATION_ABORTED: Process crashed`), /runner/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\n${summary.replace('CODE: -1', 'CODE: 0')}`), /did not finish/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\nINSTRUMENTATION_CODE: -1`), /did not finish/);
});

test('rejects failed test statuses despite a successful host process and final code', () => {
    assert.throws(() => instrumentationCount(`${status(-2)}\r\n${summary}`), /failed test/);
    assert.throws(() => instrumentationCount(`${status(-1)}\r\n${summary}`), /failed test/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\nINSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\n${summary}`), /runner/);
});
