'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {
    adbLines, crossProfileInstrumentationArguments, emulatorArguments, instrumentationCount, parseOptions,
    prepareProfileSystemInstaller, profileInstallInstrumentationArguments, requireProfileInstallInstrumentationSuccess,
    requireCrossProfileInstrumentationSuccess, requireHostInstallPointerRejection, requireHostInstallPreflight,
    requireHostInstallSuccess, requireDeploymentRejection, requireManagedProfileSuccess,
    requireNoMainUserTestPackages, requireOnlyMainUser, standaloneInstrumentationCount, waitForBoot,
} = require('./run');

test('parses Windows emulator console replies without changing the AVD name', () => {
    for (const newline of ['\n', '\r\n', '\r\r\n']) {
        assert.deepEqual(adbLines('tekit28_test' + newline + 'OK'), ['tekit28_test', 'OK']);
    }
});

const api28 = ['--avd', 'tekit28_test'];
const aosp28 = ['--avd', 'tekit28_aosp'];
const runner = 'app.tekit.daemon.test/androidx.test.runner.AndroidJUnitRunner';
const instrumentation = ['--test-apk', 'daemon-debug-androidTest.apk', '--runner', runner];
const managed = ['--managed-profile-smoke', '--target-apk', 'app-debug.apk'];
const appTestApk = ['--test-apk', 'app-debug-androidTest.apk'];
const targetSha256 = 'a'.repeat(64);
const primaryReady = `tekit-adb: primary-ready user=10 versionCode=110 sha256=${targetSha256} productVersion=3.0.0`;

test('requires an explicitly selected test AVD and mode', () => {
    assert.throws(() => parseOptions(['--smoke']), /--avd/);
    assert.throws(() => parseOptions(['--avd', 'other', '--smoke']), /--avd/);
    assert.throws(() => parseOptions(api28), /--test-apk and --runner/);
    assert.throws(() => parseOptions([...api28, '--smoke', ...instrumentation]), /cannot be combined/);
    assert.equal(parseOptions([...api28, '--smoke']).api, '28');
    assert.equal(parseOptions([...aosp28, '--smoke']).api, '28');
    assert.equal(parseOptions(['--avd', 'tekit36', '--smoke']).api, '36');
});

test('isolates Daemon lock handoff from instrumentation and deployment on Android 9', () => {
    const lock = ['--daemon-lock-smoke', '--test-apk', 'daemon-debug-androidTest.apk'];
    for (const image of [aosp28, api28]) {
        assert.equal(parseOptions([...image, ...lock]).daemonLockSmoke, true);
        assert.equal(parseOptions([...image, ...instrumentation]).daemonLockSmoke, false);
        assert.throws(() => parseOptions([...image, '--daemon-lock-smoke']), /requires only --test-apk/);
        for (const extra of [['--runner', runner], ['--target-apk', 'app.apk'], managed, ['--smoke'], ['--vpn-smoke']]) {
            assert.throws(() => parseOptions([...image, ...lock, ...extra]), /requires/);
        }
    }
    assert.throws(() => parseOptions(['--avd', 'tekit36', ...lock]), /Android 9/);
});

test('accepts the managed profile scenarios on the AOSP Android 9 AVD', () => {
    const args = [...aosp28, ...managed];
    assert.equal(parseOptions(args).managedProfileSmoke, true);
    assert.equal(parseOptions([...args, '--locked-preflight']).lockedPreflight, true);
    assert.equal(parseOptions([...args, ...appTestApk]).testApk, 'app-debug-androidTest.apk');
    assert.equal(parseOptions([...args, ...appTestApk, '--vpn-smoke']).vpnSmoke, true);
    assert.equal(parseOptions([...args, ...appTestApk, '--blocked-install-apk', 'fixture.apk']).blockedInstallApk, 'fixture.apk');
    assert.equal(parseOptions([...args, ...appTestApk, '--confirmed-install-apk', 'fixture.apk']).confirmedInstallApk, 'fixture.apk');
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

test('opts into host installation only for the blocked-install smoke with both app APKs', () => {
    const flag = '--host-install';
    const fixture = ['--blocked-install-apk', 'fixture.apk'];
    for (const avd of [aosp28, api28]) {
        const blocked = [...avd, ...managed, ...appTestApk, ...fixture];
        assert.equal(parseOptions(blocked).hostInstall, false);
        assert.equal(parseOptions([...blocked, flag]).hostInstall, true);
        assert.throws(() => parseOptions([...blocked, flag, '--vpn-smoke']), /cannot be combined/);
    }
    for (const args of [
        [...aosp28, ...instrumentation, ...fixture],
        [...aosp28, '--managed-profile-smoke', ...appTestApk, ...fixture],
        [...aosp28, ...managed, ...fixture],
        [...aosp28, ...managed, ...appTestApk, '--confirmed-install-apk', 'fixture.apk'],
    ]) {
        assert.throws(() => parseOptions([...args, flag]), /--host-install requires/);
    }
    assert.throws(() => parseOptions(['--avd', 'tekit36', ...managed, ...appTestApk, ...fixture, flag]),
        /requires tekit28_test or tekit28_aosp/);
});

test('checks shell identity and the stock emulator package inventory for host installation', async () => {
    const shellUid = 'shell id -u';
    const qemu = 'shell getprop ro.kernel.qemu';
    const packages = 'shell pm list packages -u --user 0';
    const systemPackages = 'package:android\r\r\npackage:com.android.settings';
    const preflight = (overrides = {}) => {
        const results = { [shellUid]: '2000', [qemu]: '1', [packages]: systemPackages, ...overrides };
        return requireHostInstallPreflight(async (args) => {
            const command = args.join(' ');
            assert.ok(Object.hasOwn(results, command), `Unexpected preflight probe ${command}`);
            return results[command];
        });
    };
    await preflight();
    await assert.rejects(preflight({ [shellUid]: '0' }), /ADB shell UID/);
    await assert.rejects(preflight({ [qemu]: '' }), /requires an emulator/);
    await assert.rejects(preflight({ [packages]: `${systemPackages}\npackage:com.sprd.engineermode` }),
        /without com\.sprd\.engineermode/);
    await assert.rejects(preflight({ [packages]: `${systemPackages}\npackage:app.tekit` }), /installed for Main User/);
});

test('requires the exact Bootstrap rejection for the stale pointer and rejects readiness or deployment evidence', () => {
    const reason = 'User 10 is not an enabled work profile of Main User';
    const stderr = [
        '', 'installer: failed at bootstrap', 'the bootstrap helper failed (exit 1). Helper output:',
        `tekit-adb: bootstrap failed: ${reason}`, 'installer: helper output:', 'exit: 1', '',
        '--- stderr ---', `tekit-adb: bootstrap failed: ${reason}`, '',
    ].join('\r\r\n');
    const rejection = { code: 1, stdout: '[installer] bootstrap: start\n', stderr };
    assert.doesNotThrow(() => requireHostInstallPointerRejection(rejection));
    for (const wrong of [
        { stderr: stderr.replace('failed at bootstrap', 'failed at unlock') },
        { stderr: stderr.replace('User 10', 'User 11') },
        { stderr: stderr.replace(reason, `${reason} extra`) },
        { stderr: '' },
        { code: null },
    ]) {
        assert.throws(() => requireHostInstallPointerRejection({ ...rejection, ...wrong }), /Expected Bootstrap to reject/);
    }
    assert.throws(() => requireHostInstallPointerRejection({ ...rejection, code: 0 }), /reported Primary readiness or deployment/);
    for (const marker of [primaryReady, 'installer: Primary deployed on emulator-5562']) {
        for (const stream of ['stdout', 'stderr']) {
            assert.throws(() => requireHostInstallPointerRejection({
                ...rejection, [stream]: `${rejection[stream]}${marker}\n`,
            }), /reported Primary readiness or deployment/);
        }
    }
});

test('requires a successful host installer result for the reserved serial with optional assistance failed', () => {
    const serial = 'emulator-5562';
    const deployed = `installer: Primary deployed on ${serial}`;
    const user = '  managed profile user 10';
    const assistance = '  daemon assistance failed; daemon session status unknown';
    const stdout = ['[installer] done: verified managed Primary deployment', '', deployed,
        '  app.tekit 3.0.0 (versionCode 110)', user, assistance, ''].join('\r\n');
    const verify = (output, code = 0) => requireHostInstallSuccess({ code, stdout: output }, serial);
    assert.equal(verify(stdout), '10');
    assert.throws(() => verify(stdout, 1), /Host installer exited with 1/);
    assert.throws(() => verify(stdout.replace(serial, 'emulator-5554')), /verified Primary deployment/);
    assert.throws(() => verify(`${stdout}${deployed}\n`), /verified Primary deployment/);
    for (const invalid of ['', '0', '01', '-1', '100000', '10 extra']) {
        assert.throws(() => verify(stdout.replace(user, `  managed profile user ${invalid}`)), /valid managed profile user/);
    }
    assert.throws(() => verify(`${stdout}${user}\n`), /valid managed profile user/);
    assert.throws(() => verify(stdout.replace(assistance, '')), /optional Daemon assistance failure/);
    assert.throws(() => verify(stdout.replace('assistance failed', 'assistance timed-out')), /optional Daemon assistance failure/);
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
    const start = ['shell', 'am', 'instrument', '--user', '11', '-w', '-r', '-e', 'managedProfileUser', '11'];
    const target = [
        '-e', 'class', 'app.tekit.primary.apps.ProfileInstallInstrumentedTest',
        'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
    ];
    assert.deepEqual(profileInstallInstrumentationArguments('11'), [
        ...start, '-e', 'profileInstallSmoke', 'true', ...target,
    ]);
    assert.deepEqual(profileInstallInstrumentationArguments('11', undefined, true), [
        ...start, '-e', 'profileInstallSmoke', 'true', '-e', 'unreadablePrimary', 'stage', ...target,
    ]);
    for (const installer of ['com.android.packageinstaller', 'com.google.android.packageinstaller']) {
        assert.deepEqual(profileInstallInstrumentationArguments('11', installer), [
            ...start, '-e', 'profileInstallSmoke', 'confirmed', '-e', 'systemInstaller', installer, ...target,
        ]);
    }
});

test('restores only the Google APIs installer and verifies the enabled system installer for each image', async () => {
    const list = ['shell', 'pm', 'list', 'packages', '-s', '-e', '--user', '11'];
    for (const [avd, installer, expectedCalls] of [
        [api28, 'com.google.android.packageinstaller', [
            { args: ['shell', 'pm', 'install-existing', '--user', '11', 'com.google.android.packageinstaller'], timeout: 120_000 },
            { args: list, timeout: undefined },
        ]],
        [aosp28, 'com.android.packageinstaller', [{ args: list, timeout: undefined }]],
    ]) {
        const options = parseOptions([...avd, ...managed, ...appTestApk, '--confirmed-install-apk', 'fixture.apk']);
        const calls = [];
        const requireAdb = async (args, timeout) => {
            calls.push({ args, timeout });
            return args[2] === 'list' ? `package:android\r\r\npackage:${installer}` : 'Package installed';
        };
        assert.equal(await prepareProfileSystemInstaller(requireAdb, '11', options), installer);
        assert.deepEqual(calls, expectedCalls);
        await assert.rejects(
            prepareProfileSystemInstaller(async () => `package:android\npackage:${installer}.extra`, '11', options),
            /Expected enabled system installer/,
        );
    }
});

test('requires the fresh emulator user inventory to contain only user 0', () => {
    const main = 'Users:\r\r\n\tUserInfo{0:Owner:13} running';
    assert.doesNotThrow(() => requireOnlyMainUser(main));
    assert.throws(() => requireOnlyMainUser(`${main}\r\n\tUserInfo{10:Work:30}`), /only Android user 0/);
    assert.throws(() => requireOnlyMainUser(main.replace('{0:', '{10:')), /only Android user 0/);
    assert.throws(() => requireOnlyMainUser('Error: unable to get users'), /only Android user 0/);
});

for (const marker of ['MANAGED_PROFILE_LOCKED_OK user=0', 'MANAGED_PROFILE_UNREADY_OK user=10']) {
    test(`requires only ${marker} and rejects any readiness receipt`, () => {
        const verify = (stdout, stderr = '') => requireDeploymentRejection({ stdout, stderr }, marker);
        assert.doesNotThrow(() => verify(`diagnostic\r\r\n${marker}\r\r\n`, 'shell warning\n'));
        for (const output of ['', marker.replace(/user=\d+/, 'user=11'), `${marker} extra`, ` ${marker}`]) {
            assert.throws(() => verify(output), /deployment rejection/);
        }
        assert.throws(() => verify('', marker), /deployment rejection/);
        for (const extra of [
            marker,
            ` ${marker}`,
            `${marker} extra`,
            primaryReady,
            'MANAGED_PROFILE_RELAUNCH_OK user=10',
            'MANAGED_PROFILE_REINSTALL_OK user=10',
            'MANAGED_PROFILE_SMOKE_OK user=10 retained=11 primaryVersionCode=110',
        ]) {
            assert.throws(() => verify(`${marker}\n${extra}\n`), /deployment rejection/);
            assert.throws(() => verify(marker, extra), /deployment rejection/);
        }
    });
}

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

test('requires ordered Primary deployment receipts and the same APK on reinstall', () => {
    const ready = primaryReady;
    const launch = 'MANAGED_PROFILE_RELAUNCH_OK user=10';
    const reinstall = 'MANAGED_PROFILE_REINSTALL_OK user=10';
    const report = 'MANAGED_PROFILE_SMOKE_OK user=10 retained=8 primaryVersionCode=110';
    const verify = (...lines) => requireManagedProfileSuccess(lines.join('\r\r\n'), targetSha256, true);
    assert.equal(verify(ready, launch, ready.replace(' productVersion=', ' versionName=tekit productVersion='), reinstall, report), '10');
    assert.throws(() => verify(ready, launch, ready.replace('3.0.0', '3.0.1'), reinstall, report), /deployment receipts/);
    assert.throws(() => verify(ready, launch, reinstall, report), /deployment receipts/);
    assert.throws(() => verify(ready, launch, ready.replace('=110', '=111'), reinstall, report), /deployment receipts/);
    const wrongApk = ready.replace(targetSha256, 'b'.repeat(64));
    assert.throws(() => verify(wrongApk, launch, ready, reinstall, report), /Primary APK SHA-256/);
    assert.throws(() => verify(ready, launch, wrongApk, reinstall, report), /Primary APK SHA-256/);
    assert.throws(() => verify(ready, ready, reinstall, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, launch, ready, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, launch.replace('=10', '=11'), ready, reinstall, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, ready, launch, reinstall, report), /relaunch and reinstall/);
    assert.throws(() => verify(ready, launch, ready, report, reinstall), /relaunch and reinstall/);
});

test('requires one verified managed profile, Primary version and APK digest from the device', () => {
    const report = 'MANAGED_PROFILE_SMOKE_OK user=10 retained=11 primaryVersionCode=110';
    const ready = primaryReady;
    const verify = (...lines) => requireManagedProfileSuccess(lines.join('\r\r\n'), targetSha256);
    assert.equal(verify(ready, report, ''), '10');
    assert.throws(() => verify(report), /deployment receipts/);
    assert.throws(() => verify(report, ready), /deployment receipts/);
    assert.throws(() => verify(ready.replace('user=10', 'user=11'), report), /deployment receipts/);
    assert.throws(() => verify(ready.replace(targetSha256, 'b'.repeat(64)), report), /Primary APK SHA-256/);
    for (const malformed of [
        ready.replace(` sha256=${targetSha256}`, ''),
        ready.replace(targetSha256, targetSha256.slice(1)),
        ready.replace(targetSha256, targetSha256.toUpperCase()),
        ` ${ready}`,
    ]) {
        assert.throws(() => verify(malformed, report), /deployment receipts/);
        assert.throws(() => verify(ready, malformed, report), /deployment receipts/);
    }
    assert.throws(() => verify(), /verified profile/);
    assert.throws(() => verify(report, report, ''), /verified profile/);
    assert.throws(() => verify(report.replace('user=10', 'user=0')), /verified profile/);
    assert.throws(() => verify(report.replace('retained=11', 'retained=15')), /verified profile/);
    assert.throws(() => verify(report.replace(' primaryVersionCode=110', '')), /ready Primary/);
    assert.throws(() => verify(report.replace('=110', '=0')), /ready Primary/);
    assert.throws(() => verify(report.replace('=110', '=2147483648')), /ready Primary/);
});

test('accepts only bounded positive integer deadlines', () => {
    for (const value of ['0', '-2', '0.5', 'Infinity', '1801']) {
        assert.throws(() => parseOptions([...api28, '--smoke', `--boot-timeout=${value}`]), /1 to 1800/);
    }
    const defaults = parseOptions([...aosp28, ...instrumentation]);
    assert.equal(defaults.bootTimeout, 240_000);
    assert.equal(defaults.testTimeout, 180_000);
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
    for (const avd of ['tekit28_test', 'tekit28_aosp']) {
        assert.deepEqual(emulatorArguments(avd, 5564, 36124, 'temporary data/userdata-qemu.img'), [
            '-avd', avd, '-port', '5564', '-report-console', 'tcp:36124,max=5',
            '-read-only', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'software',
            '-data', 'temporary data/userdata-qemu.img',
        ]);
    }
});

const fingerprint = 'brand/product/device:9/build/123:userdebug/test-keys';
const mainPackages = 'shell pm list packages --user 0';
const abiProperty = 'shell getprop ro.product.cpu.abi';
const fingerprintProperty = 'shell getprop ro.build.fingerprint';

function bootImage(avd, overrides = {}, bootTimeout = '240') {
    const options = parseOptions([...avd, '--smoke', '--boot-timeout', bootTimeout]);
    const responses = new Map([
        ['emu avd name', `${options.avd}\r\r\nOK`],
        ['shell getprop sys.boot_completed', '1'],
        ['shell getprop ro.build.version.sdk', options.api],
        ['shell pm path android', 'package:/system/framework/framework-res.apk'],
        ...(options.api === '28' ? [[abiProperty, 'x86_64'], [fingerprintProperty, fingerprint]] : []),
        ...(options.avd === 'tekit28_aosp' ? [[mainPackages, 'package:android\r\r\npackage:com.android.packageinstaller']] : []),
        ...Object.entries(overrides),
    ]);
    const adb = async (args, timeout) => {
        assert.ok(timeout > 0 && timeout <= Math.min(options.bootTimeout, 10_000));
        const stdout = responses.get(args.join(' '));
        assert.notEqual(stdout, undefined, `Unexpected probe ${args.join(' ')}`);
        return { code: 0, stdout };
    };
    return waitForBoot(adb, { received: () => true }, options, new AbortController().signal);
}

test('reads API 28 image evidence using both the boot deadline and the per-command limit', async () => {
    assert.deepEqual(await bootImage(aosp28, {}, '1'), { abi: 'x86_64', fingerprint });
    assert.deepEqual(await bootImage(api28), { abi: 'x86_64', fingerprint });
    assert.equal(await bootImage(['--avd', 'tekit36']), undefined);
});

test('rejects AOSP Android 9 image mismatches before starting a fixture', async () => {
    await assert.rejects(bootImage(aosp28, { [abiProperty]: 'x86' }), /Expected x86_64/);
    await assert.rejects(bootImage(aosp28, { [fingerprintProperty]: '' }), /build fingerprint/);
    await assert.rejects(bootImage(aosp28, {
        [mainPackages]: 'package:android\npackage:com.android.packageinstaller.extra\npackage:com.google.android.packageinstaller',
    }), /Expected com\.android\.packageinstaller/);
    await assert.rejects(bootImage(aosp28, {
        [mainPackages]: 'package:com.android.packageinstaller',
    }), /Main User package list/);
    await assert.rejects(bootImage(aosp28, {
        [mainPackages]: 'package:android\npackage:com.android.packageinstaller\npackage:com.google.android.gms',
    }), /Google Play Services/);
});

function status(code, name = 'executes') {
    return [
        'INSTRUMENTATION_STATUS: class=app.tekit.daemon.SomeTest',
        `INSTRUMENTATION_STATUS: test=${name}`,
        `INSTRUMENTATION_STATUS_CODE: ${code}`,
    ].join('\r\n');
}

const summary = 'INSTRUMENTATION_RESULT: stream=\r\n\r\nTime: 0.02\r\n\r\nOK (1 test)\r\n\r\nINSTRUMENTATION_CODE: -1';

test('requires the shared Companion connection, live preferences and Dock dispatch in each scenario', () => {
    const ordinaryOutput = `${status(0)}\r\n${summary}`;
    const vpnReport = 'INSTRUMENTATION_STATUS: tekitVpnSmoke=passed';
    const liveRestart = 'INSTRUMENTATION_STATUS: tekitLiveProfileRestart=passed';
    const vpnOwners = 'INSTRUMENTATION_STATUS: tekitVpnOwners=passed';
    const vpnTraffic = 'INSTRUMENTATION_STATUS: tekitVpnTraffic=passed';
    const profileReport = 'INSTRUMENTATION_STATUS: tekitProfileAvailabilitySmoke=passed';
    const pointerReport = 'INSTRUMENTATION_STATUS: tekitPrimaryPointer=passed';
    assert.throws(() => requireCrossProfileInstrumentationSuccess(ordinaryOutput, false), /tekitProfileAvailabilitySmoke=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(ordinaryOutput, true), /tekitVpnSmoke=passed/);
    const reader = 'INSTRUMENTATION_STATUS: tekitStatusReader=passed';
    const vpnPointer = 'INSTRUMENTATION_STATUS: tekitVpnPointer=passed';
    const liveSync = 'INSTRUMENTATION_STATUS: tekitLivePreferenceSync=passed';
    const connection = 'INSTRUMENTATION_STATUS: tekitConnectCompanion=passed';
    const dock = 'INSTRUMENTATION_STATUS: tekitDockForwarding=passed';
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${profileReport}\r\n${reader}\r\n${ordinaryOutput}`, false), /tekitPrimaryPointer=passed/);
    const commonReports = [reader, vpnPointer, liveSync, connection, dock].join('\r\n');
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnReport}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitLiveProfileRestart=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnReport}\r\n${liveRestart}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitVpnOwners=passed/);
    const vpnSession = [vpnReport, liveRestart, vpnOwners].join('\r\n');
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnSession}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitVpnTraffic=passed/);
    for (const [vpn, scenario] of [
        [false, `${profileReport}\r\n${pointerReport}`],
        [true, `${vpnSession}\r\n${vpnTraffic}`],
    ]) {
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${scenario}\r\n${vpnPointer}\r\n${ordinaryOutput}`, vpn),
            /tekitStatusReader=passed/);
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${scenario}\r\n${reader}\r\n${ordinaryOutput}`, vpn),
            /tekitVpnPointer=passed/);
        const reported = `${scenario}\r\r\n${reader}\r\n${vpnPointer}`;
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${reported}\r\n${ordinaryOutput}`, vpn),
            /tekitLivePreferenceSync=passed/);
        assert.throws(() => requireCrossProfileInstrumentationSuccess(`${reported}\r\n${liveSync}\r\n${ordinaryOutput}`, vpn),
            /tekitConnectCompanion=passed/);
        assert.throws(() => requireCrossProfileInstrumentationSuccess(
            `${reported}\r\n${liveSync}\r\n${connection}\r\n${ordinaryOutput}`, vpn), /tekitDockForwarding=passed/);
        assert.doesNotThrow(() => requireCrossProfileInstrumentationSuccess(
            `${scenario}\r\n${commonReports}\r\n${ordinaryOutput}`, vpn));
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
        let complete = `INSTRUMENTATION_STATUS: ${additional}\r\n${installOnly}`;
        if (!confirmed) {
            assert.throws(() => requireProfileInstallInstrumentationSuccess(complete, false), /tekitFilesDock/);
            complete = `INSTRUMENTATION_STATUS: tekitFilesDock=passed\r\n${complete}`;
            assert.throws(() => requireProfileInstallInstrumentationSuccess(complete, false), /tekitFloatingDock/);
            complete = `INSTRUMENTATION_STATUS: tekitFloatingDock=passed\r\n${complete}`;
        }
        assert.doesNotThrow(() => requireProfileInstallInstrumentationSuccess(complete, confirmed));
        assert.throws(() => requireProfileInstallInstrumentationSuccess(`${report}\r\n${summary}`, confirmed), /at least one/);
    }
});

test('single-user App instrumentation must complete the remote handshake', () => {
    const appRunner = 'app.tekit.test/androidx.test.runner.AndroidJUnitRunner';
    const passed = `${status(0)}\r\n${summary}`;
    const marker = 'INSTRUMENTATION_STATUS: tekitDaemonHandshake=passed';
    assert.equal(standaloneInstrumentationCount(passed, runner), 1);
    assert.throws(() => standaloneInstrumentationCount(passed, appRunner), /tekitDaemonHandshake/);
    assert.throws(() => standaloneInstrumentationCount(`${marker}\n${summary}`, appRunner), /at least one/);
    assert.equal(standaloneInstrumentationCount(`${marker}\r\r\n${passed}`, appRunner), 1);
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
