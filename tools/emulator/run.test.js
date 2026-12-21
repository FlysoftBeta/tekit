'use strict';

const assert = require('node:assert/strict');
const { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const { apkSha256 } = require('../../boot/installer/primary-receipt');
const {
    adbLines, crossProfileInstrumentationArguments, emulatorArguments, instrumentationCount, parseOptions,
    pinPrimaryUpdateApks, runCrossProfileSmoke, runManagedProfileSmoke, runPrimaryUpdateSmoke, runProfileInstallAndDeletionSmoke,
    runDaemonCompanionLifecycleSmoke,
    prepareProfileSystemInstaller, profileInstallInstrumentationArguments, requireProfileInstallInstrumentationSuccess,
    requireCrossProfileInstrumentationSuccess, requireHostInstallPointerRejection, requireHostInstallPreflight,
    requireHostInstallSuccess, checkPrimaryHandshake, requireDeploymentRejection, requireManagedProfileSuccess,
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
const updateArgs = [
    '--update-apk', 'candidate.apk', '--daemon-test-apk', 'daemon-debug-androidTest.apk',
    '--update-product-version', '3.0.0',
];
const targetSha256 = 'a'.repeat(64);
const primaryReady = `tekit-adb: primary-ready user=10 versionCode=110 sha256=${targetSha256} versionName=tekit productVersion=3.0.0`;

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

test('requires the complete and exclusive Android 9 Primary update scenario', () => {
    for (const avd of [api28, aosp28]) {
        const options = parseOptions([...avd, ...managed, ...appTestApk, ...updateArgs]);
        assert.equal(options.targetApk, 'app-debug.apk');
        assert.equal(options.testApk, 'app-debug-androidTest.apk');
        assert.equal(options.updateApk, 'candidate.apk');
        assert.equal(options.daemonTestApk, 'daemon-debug-androidTest.apk');
        assert.equal(options.updateProductVersion, '3.0.0');
        assert.equal(options.realUpdate, false);
        assert.equal(parseOptions([...avd, ...managed, ...appTestApk, ...updateArgs, '--real-update']).realUpdate, true);
    }
    const flags = [...managed, ...appTestApk, ...updateArgs];
    assert.throws(() => parseOptions([...api28, ...managed, ...appTestApk, '--real-update']), /Primary update smoke requires/);
    assert.throws(() => parseOptions(['--avd', 'tekit36', ...flags]), /Android 9 test AVD/);
    assert.throws(() => parseOptions([...api28, ...flags.slice(1)]), /Primary update smoke requires/);
    for (const required of ['--target-apk', '--test-apk', '--update-apk', '--daemon-test-apk', '--update-product-version']) {
        const index = flags.indexOf(required);
        assert.throws(() => parseOptions([...api28, ...flags.slice(0, index), ...flags.slice(index + 2)]),
            /Primary update smoke requires/);
        assert.throws(() => parseOptions([...api28, ...flags.slice(0, index + 1), ' ', ...flags.slice(index + 2)]),
            /requires a nonempty value/);
    }
    for (const conflict of [
        ['--smoke'], ['--daemon-lock-smoke'], ['--runner', runner], ['--locked-preflight'], ['--vpn-smoke'],
        ['--blocked-install-apk', 'fixture.apk'], ['--confirmed-install-apk', 'fixture.apk'], ['--host-install'],
    ]) {
        assert.throws(() => parseOptions([...api28, ...flags, ...conflict]),
            new RegExp(`cannot be combined with ${conflict[0]}`));
    }
    for (const version of ['0.0.1', '03.0.0', '3.0', '3.0.0-rc', '3.0.0\n']) {
        assert.throws(() => parseOptions([...api28, ...flags.slice(0, -1), version]), /canonical dotted product version/);
    }
});

function runnerTestDirectory(context) {
    const root = path.resolve(__dirname, '../../develop/tmp');
    mkdirSync(root, { recursive: true });
    const directory = mkdtempSync(path.join(root, 'emulator-runner-test-'));
    context.after(() => rmSync(directory, { recursive: true }));
    return directory;
}

test('pins both Primary APK inputs and rejects identical bytes under different filenames', async (context) => {
    const directory = runnerTestDirectory(context);
    const baseline = path.join(directory, 'baseline.apk');
    const candidate = path.join(directory, 'candidate.apk');
    writeFileSync(baseline, 'baseline');
    writeFileSync(candidate, 'baseline');
    await assert.rejects(pinPrimaryUpdateApks(baseline, candidate, directory), /different baseline and candidate/);

    writeFileSync(candidate, 'candidate');
    const expectedSha256 = await apkSha256(candidate);
    const pinned = await pinPrimaryUpdateApks(baseline, candidate, directory);
    writeFileSync(baseline, 'rebuilt baseline');
    writeFileSync(candidate, 'rebuilt candidate');
    assert.equal(readFileSync(pinned.target, 'utf8'), 'baseline');
    assert.equal(readFileSync(pinned.updateApk, 'utf8'), 'candidate');
    assert.equal(await apkSha256(pinned.updateApk), expectedSha256);
    assert.equal(pinned.updateSha256, expectedSha256);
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

test('allows an existing APK only in the standalone Android 9 managed profile scenario', () => {
    const flag = '--existing-apk';
    const args = [...api28, ...managed, flag];
    for (const image of [api28, aosp28]) {
        assert.equal(parseOptions([...image, ...managed]).existingApk, false);
        assert.equal(parseOptions([...image, ...managed, flag]).existingApk, true);
    }
    assert.throws(() => parseOptions(['--avd', 'tekit36', ...managed, flag]), /requires an Android 9 test AVD/);
    assert.throws(() => parseOptions([...api28, ...instrumentation, flag]), /with --managed-profile-smoke/);
    assert.throws(() => parseOptions([...api28, '--managed-profile-smoke', flag]), /and --target-apk/);
    assert.throws(() => parseOptions([...args, 'other.apk']), /Unexpected argument/);
    for (const conflict of [
        ['--locked-preflight'], appTestApk, ['--runner', runner], ['--smoke'], ['--daemon-lock-smoke'],
        ['--vpn-smoke'], ['--blocked-install-apk', 'fixture.apk'], ['--confirmed-install-apk', 'fixture.apk'],
        ['--host-install'], updateArgs,
    ]) {
        assert.throws(() => parseOptions([...args, ...conflict]), new RegExp(`cannot be combined with ${conflict[0]}`));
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

test('opts into host installation only for the blocked-install or VPN smoke with both app APKs', () => {
    const flag = '--host-install';
    const fixture = ['--blocked-install-apk', 'fixture.apk'];
    const vpn = ['--vpn-smoke'];
    for (const variant of [fixture, vpn]) {
        for (const avd of [aosp28, api28]) {
            const smoke = [...avd, ...managed, ...appTestApk, ...variant];
            assert.equal(parseOptions(smoke).hostInstall, false);
            assert.equal(parseOptions([...smoke, flag]).hostInstall, true);
        }
        for (const args of [
            [...aosp28, ...instrumentation, ...variant],
            [...aosp28, '--managed-profile-smoke', ...appTestApk, ...variant],
            [...aosp28, ...managed, ...variant],
        ]) {
            assert.throws(() => parseOptions([...args, flag]), /--host-install requires/);
        }
        assert.throws(() => parseOptions(['--avd', 'tekit36', ...managed, ...appTestApk, ...variant, flag]),
            /requires tekit28_test or tekit28_aosp/);
        assert.throws(() => parseOptions([...aosp28, ...managed, ...appTestApk, ...variant, flag, '--locked-preflight']),
            /--locked-preflight cannot be combined/);
    }
    const host = [...aosp28, ...managed, ...appTestApk, flag];
    const confirmed = ['--confirmed-install-apk', 'fixture.apk'];
    assert.throws(() => parseOptions(host), /--host-install requires/);
    assert.throws(() => parseOptions([...host, ...confirmed]), /--host-install requires/);
    assert.throws(() => parseOptions([...host, ...fixture, ...vpn]), /--blocked-install-apk cannot be combined with --vpn-smoke/);
    assert.throws(() => parseOptions([...host, ...confirmed, ...vpn]), /--confirmed-install-apk cannot be combined with --vpn-smoke/);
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

test('requires the exact Bootstrap rejection for a malformed pointer and rejects readiness or deployment evidence', () => {
    const reason = 'Invalid tekit_managed_profile_user deployment pointer';
    const stderr = [
        '', 'installer: failed at bootstrap', 'the bootstrap helper failed (exit 1). Helper output:',
        `tekit-adb: bootstrap failed: ${reason}`, 'installer: helper output:', 'exit: 1', '',
        '--- stderr ---', `tekit-adb: bootstrap failed: ${reason}`, '',
    ].join('\r\r\n');
    const rejection = { code: 1, stdout: '[installer] bootstrap: start\n', stderr };
    assert.doesNotThrow(() => requireHostInstallPointerRejection(rejection));
    for (const wrong of [
        { stderr: stderr.replace('failed at bootstrap', 'failed at unlock') },
        { stderr: stderr.replace(reason, 'User 10 is not an enabled work profile of Main User') },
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
    assert.deepEqual(verify(stdout), { profileUser: '10', productVersion: '3.0.0' });
    assert.throws(() => verify(stdout.replace('3.0.0', 'tekit')), /product version/);
    assert.throws(() => verify(stdout.replace('110', '111')), /fixed Android code/);
    assert.throws(() => verify(stdout + '  app.tekit 3.0.0 (versionCode 110)'), /product version/);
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

test('requires a fresh Companion install on the first Primary handshake and the same APK in both users', async () => {
    const profileUser = '10';
    const productVersion = '3.0.0';
    const apk = '/data/app/app.tekit-a_b-c==/base.apk';
    const target = 'TEKIT_BRIDGE_TARGET_OK user=10 productVersion=3.0.0';
    const rejection = 'TEKIT_BRIDGE_VERSION_OK user=10 productVersion=3.0.0';
    const handshake = 'TEKIT_BRIDGE_HANDSHAKE_OK user=10 productVersion=3.0.0';
    const install = 'TEKIT_BRIDGE_INSTALL_OK user=10 productVersion=3.0.0';
    const steps = [target, rejection, install, handshake];
    const complete = steps.join('\r\r\n');
    const observationMarker = (phase) => `TEKIT_DAEMON_OBSERVATION_${phase}_OK user=10 productVersion=3.0.0`;
    const verify = async (reply, {
        path = apk, bothUsers = false, observations = {}, inventory = 'package:android', mainPath = `package:${apk}`,
    } = {}) => {
        const calls = [];
        let bridgeRunning = false;
        await checkPrimaryHandshake(async (args) => {
            if (args[1] === 'pm') {
                if (args[2] === 'list') {
                    assert.deepEqual(args, ['shell', 'pm', 'list', 'packages', '--user', '0']);
                    calls.push('inventory');
                    return inventory;
                }
                if (args[4] === '0') {
                    assert.deepEqual(args, ['shell', 'pm', 'path', '--user', '0', 'app.tekit']);
                    calls.push('readback');
                    return mainPath;
                }
                assert.deepEqual(args, ['shell', 'pm', 'path', '--user', profileUser, 'app.tekit']);
                return `package:${path}`;
            }
            if (args[1] !== 'su') {
                const phase = args.at(-1);
                assert.ok(['OFFLINE', 'READY', 'WITHDRAWN'].includes(phase));
                assert.deepEqual(args, [
                    'shell', '/system/bin/env', `CLASSPATH=${apk}`, '/system/bin/app_process', '/system/bin',
                    'app.tekit.adb.PrimaryDaemonObservationSmokeMain', profileUser, phase,
                ]);
                assert.equal(bridgeRunning, phase === 'READY');
                calls.push(phase);
                return observations[phase] ?? `diagnostic\r\r\n${observationMarker(phase)}\r\r\n`;
            }
            assert.deepEqual(args, [
                'shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${apk}`, '/system/bin/app_process',
                '/system/bin', 'app.tekit.daemon.BridgeVersionSmokeMain', profileUser,
                ...(bothUsers ? ['--both-users'] : []),
            ]);
            calls.push('bridge');
            bridgeRunning = true;
            await Promise.resolve();
            bridgeRunning = false;
            return reply;
        }, { profileUser, productVersion }, { bothUsers });
        assert.deepEqual(calls, bothUsers ? ['bridge'] : ['inventory', 'OFFLINE', 'bridge', 'READY', 'WITHDRAWN', 'readback']);
    };
    await verify(`diagnostic\r\r\n${complete}\r\r\n`);
    const invalid = /Expected ordered bridge results/;
    for (const step of steps) {
        for (const replacement of ['', step.replace('10', '11'), step.replace('3.0.0', '3.0.1'), `${step}\n${step}`]) {
            await assert.rejects(verify(complete.replace(step, replacement)), invalid);
        }
    }
    for (const order of [[rejection, target, install, handshake], [target, rejection, handshake, install]]) {
        await assert.rejects(verify(order.join('\n')), invalid);
    }
    await assert.rejects(verify(complete, { inventory: 'package:android\npackage:app.tekit' }), /installed for Main User/);
    for (const mainPath of ['', 'package:/data/app/app.tekit-other/base.apk', `package:${apk}\npackage:/tmp/split.apk`]) {
        await assert.rejects(verify(complete, { mainPath }), /share Primary's installed APK/);
    }
    for (const other of [apk.replace('app.tekit', 'other'), apk + '\npackage:/data/app/split.apk', '/tmp/base.apk']) {
        await assert.rejects(verify(complete, { path: other }), /one installed Primary base APK/);
    }
    for (const [phase, output] of [
        ['OFFLINE', ''],
        ['READY', observationMarker('READY').replace('3.0.0', '3.0.1')],
        ['READY', observationMarker('READY').replace('user=10', 'user=0')],
        ['WITHDRAWN', `${observationMarker('WITHDRAWN')}\n${observationMarker('WITHDRAWN')}`],
        ['WITHDRAWN', observationMarker('OFFLINE')],
    ]) {
        await assert.rejects(verify(complete, { observations: { [phase]: output } }),
            new RegExp(`Expected TEKIT_DAEMON_OBSERVATION_${phase}_OK`));
    }
    const users = 'TEKIT_BRIDGE_USERS_OK user=10 productVersion=3.0.0';
    const resumed = [target, rejection, handshake].join('\n');
    const afterRestart = `${resumed}\n${users}`;
    await verify(afterRestart, { bothUsers: true });
    await assert.rejects(verify(afterRestart), invalid);
    for (const reply of [
        resumed, `${users}\n${resumed}`, `${afterRestart}\n${users}`, `${complete}\n${users}`,
        `${resumed}\n${users.replace('10', '0')}`, `${resumed}\n${users.replace('3.0.0', '3.0.1')}`,
    ]) {
        await assert.rejects(verify(reply, { bothUsers: true }), invalid);
    }
});

test('passes only the selected smoke check to cross-profile instrumentation', () => {
    const sharingArgs = [...api28, ...managed, ...appTestApk];
    const start = ['shell', 'am', 'instrument', '--user', '0', '-w', '-r', '-e', 'managedProfileUser', '10'];
    const target = [
        '-e', 'class', 'app.tekit.sharing.CrossProfileStatusSharingInstrumentedTest',
        'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
    ];
    const instrument = (...args) => {
        const { vpnSmoke, hostInstall } = parseOptions([...sharingArgs, ...args]);
        return crossProfileInstrumentationArguments('10', vpnSmoke, hostInstall);
    };
    assert.deepEqual(instrument(), [
        ...start, '-e', 'profileAvailabilitySmoke', 'true', ...target,
    ]);
    assert.deepEqual(instrument('--vpn-smoke'), [
        ...start, '-e', 'vpnSmoke', 'true', ...target,
    ]);
    assert.deepEqual(instrument('--vpn-smoke', '--host-install'), [
        ...start, '-e', 'vpnSmoke', 'true', '-e', 'hostInstall', 'true', ...target,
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
        ...start, '-e', 'profileInstallSmoke', 'true', '-e', 'installCompanion', 'false',
        '-e', 'unreadablePrimary', 'stage', ...target,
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

for (const marker of ['MANAGED_PROFILE_LOCKED_OK user=0', 'MANAGED_PROFILE_PREPARATION_FAILED_OK user=10']) {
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
    assert.throws(() => requireNoMainUserTestPackages(`${systemPackages}package:app.tekit.test`, ['app.tekit.test']),
        /app\.tekit\.test is installed for Main User/);
    assert.throws(() => requireNoMainUserTestPackages('Error: unable to list packages'), /Could not read/);
});

test('requires ordered Primary deployment receipts and the same APK on reinstall', () => {
    const ready = primaryReady;
    const interrupted = 'MANAGED_PROFILE_START_INTERRUPTED user=10';
    const launch = 'MANAGED_PROFILE_RELAUNCH_OK user=10';
    const reinstall = 'MANAGED_PROFILE_REINSTALL_OK user=10';
    const report = 'MANAGED_PROFILE_SMOKE_OK user=10 retained=8 primaryVersionCode=110';
    const check = (...lines) => requireManagedProfileSuccess(lines.join('\r\r\n'), targetSha256, { verifyRelaunch: true });
    const verify = (...lines) => check(interrupted, ...lines);
    const done = [launch, ready, reinstall, report];
    assert.throws(() => check(ready, ...done), /interrupted first start/);
    assert.throws(() => check(interrupted.replace('=10', '=11'), ready, ...done), /interrupted first start/);
    assert.throws(() => check(ready, interrupted, ...done), /interrupted first start/);
    assert.throws(() => check(interrupted, interrupted, ready, ...done), /interrupted first start/);
    assert.equal(verify(ready, launch, ready, reinstall, report), '10');
    assert.throws(() => verify(ready, launch, ready.replace(' versionName=tekit', ''), reinstall, report), /deployment receipts/);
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
        ready.replace(' versionName=tekit', ''),
        ready.replace('versionName=tekit', 'versionName=3.0.0'),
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

test('requires the existing APK marker for the verified profile between readiness and completion', () => {
    const marker = 'MANAGED_PROFILE_EXISTING_APK_OK user=10';
    const report = 'MANAGED_PROFILE_SMOKE_OK user=10 retained=11 primaryVersionCode=110';
    const verify = (...lines) => requireManagedProfileSuccess(lines.join('\r\r\n'), targetSha256, { existingApk: true });
    assert.equal(verify(primaryReady, marker, report), '10');
    for (const output of [
        [primaryReady, report],
        [primaryReady, marker.replace('=10', '=11'), report],
        [primaryReady, `${marker} unexpected`, report],
        [primaryReady, marker, marker, report],
        [marker, primaryReady, report],
        [primaryReady, report, marker],
    ]) {
        assert.throws(() => verify(...output), /existing APK verification after Primary readiness/);
    }
    assert.throws(() => verify(primaryReady, primaryReady, marker, report), /deployment receipts/);
});

test('accepts only bounded positive integer deadlines', () => {
    for (const value of ['0', '-2', '0.5', 'Infinity', '1801']) {
        assert.throws(() => parseOptions([...api28, '--smoke', `--boot-timeout=${value}`]), /1 to 1800/);
    }
    const defaults = parseOptions([...aosp28, ...instrumentation]);
    assert.equal(defaults.bootTimeout, 240_000);
    assert.equal(defaults.testTimeout, 180_000);
    assert.equal(parseOptions([...aosp28, ...managed, ...appTestApk, '--vpn-smoke']).testTimeout, 270_000);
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

test('requires the targeted Daemon to confirm, finish and clear a real profile deletion', async () => {
    const user = '10';
    const main = 'Users:\n\tUserInfo{0:Owner:13} running';
    const installed = 'INSTRUMENTATION_STATUS: tekitProfileInstall=installedThroughDaemon';
    const request = `INSTRUMENTATION_STATUS: tekitManagedProfileDelete=user=${user} daemonPid=333`;
    const ended = 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0';
    const killed = [installed, request, 'INSTRUMENTATION_STATUS_CODE: 2', ended].join('\n');
    const returned = [installed, request, 'INSTRUMENTATION_STATUS_CODE: 2',
        'INSTRUMENTATION_STATUS: tekitManagedProfileDeleteResult=deleted',
        status(0, 'profileInstallFollowsSystemPolicy'), summary].join('\n');
    const tag = 'tekit-daemon-managed-profile-delete';
    const confirmed = `I/${tag}(  333): confirmed that managed profile ${user} is absent`;
    const base = '/data/app/app.tekit-ABC==/base.apk';
    const pointer = 'tekit_managed_profile_user';
    const timeout = 180_000;
    async function exercise({ app = killed, daemonCode = 0, logs = confirmed, users = main, marker = 'null' } = {}) {
        const steps = [
            [['shell', 'pm', 'path', '--user', user, 'app.tekit'], `package:${base}`],
            [['shell', 'settings', 'get', 'global', pointer], user],
            [['shell', 'pm', 'list', 'packages', '--user', '0'], 'package:android'],
            [['shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${base}`, '/system/bin/app_process', '/system/bin',
                'app.tekit.daemon.DaemonMain', 'daemon', user], '', timeout + 10_000, daemonCode],
            [['shell', 'am', 'instrument', '--user', user, '-w', '-r',
                '-e', 'managedProfileUser', user, '-e', 'profileInstallSmoke', 'online',
                '-e', 'class', 'app.tekit.primary.apps.ProfileInstallInstrumentedTest',
                'app.tekit.test/androidx.test.runner.AndroidJUnitRunner'], app, timeout],
            [['shell', 'logcat', '-d', '-v', 'brief', '-s', `${tag}:I`], logs],
            [['shell', 'pm', 'list', 'users'], users],
            [['shell', 'settings', 'get', 'global', pointer], marker],
        ];
        const adb = async (actual, deadline) => {
            assert.ok(steps.length > 0, `Unexpected ADB call ${actual.join(' ')}`);
            const [expected, stdout, expectedDeadline, code = 0] = steps.shift();
            assert.deepEqual(actual, expected);
            assert.equal(deadline, expectedDeadline);
            return { code, stdout, stderr: '' };
        };
        await runProfileInstallAndDeletionSmoke(adb, user, timeout);
        assert.equal(steps.length, 0);
    }

    await exercise();
    await exercise({ app: returned });
    await assert.rejects(exercise({ app: ended }), /Expected online installation and a deletion request/);
    await assert.rejects(exercise({ app: killed.replace('STATUS_CODE: 2', 'STATUS_CODE: -2') }), /instrumentation reported/);
    await assert.rejects(exercise({ daemonCode: 1 }), /DaemonMain daemon 10 failed/);
    await assert.rejects(exercise({ logs: confirmed.replace('333', '334') }), /Daemon PID 333 did not confirm deletion/);
    await assert.rejects(exercise({ users: `${main}\n\tUserInfo{10:Work:30}` }), /only Android user 0/);
    await assert.rejects(exercise({ marker: user }), /did not clear tekit_managed_profile_user/);
});

test('verifies real Daemon VPN recovery before removal and preserves the targeted Primary', async () => {
    const user = '10';
    const base = '/data/app/app.tekit-ABC==/base.apk';
    const timeout = 180_000;
    const pathFor = userId => ['shell', 'pm', 'path', '--user', userId, 'app.tekit'];
    const instrument = (userId, flag, method) => [
        'shell', 'am', 'instrument', '--user', userId, '-w', '-r',
        '-e', 'managedProfileUser', user, '-e', flag, 'true',
        '-e', 'class', `app.tekit.sharing.${method}`, 'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
    ];
    const report = name => `INSTRUMENTATION_STATUS: tekit${name}=passed\n${status(0)}\n${summary}`;
    async function exercise({
        vpn = report('DaemonVpnRecovery'), remove = report('RealCompanionRemoval'), main = 'package:android',
        primary = base, pointer = user,
    } = {}) {
        const steps = [
            [pathFor(user), `package:${base}`],
            [pathFor('0'), `package:${base}`],
            [['shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${base}`, '/system/bin/app_process', '/system/bin',
                'app.tekit.daemon.DaemonMain', 'daemon', user], '', 2 * timeout + 10_000],
            [instrument('0', 'daemonVpnRecovery',
                'CrossProfileStatusSharingInstrumentedTest#daemonRecoversOwnerlessMainUserVpnPolicy'), vpn, timeout],
            [instrument(user, 'realCompanionRemoval',
                'SetupConnectionInstrumentedTest#removesCompanionThroughTheReadyDaemon'), remove, timeout],
            [['shell', 'pm', 'list', 'packages', '--user', '0'], main],
            [pathFor(user), `package:${primary}`],
            [['shell', 'settings', 'get', 'global', 'tekit_managed_profile_user'], pointer],
        ];
        await runDaemonCompanionLifecycleSmoke(async (args, deadline) => {
            const [expected, stdout, expectedDeadline] = steps.shift();
            assert.deepEqual(args, expected);
            assert.equal(deadline, expectedDeadline);
            return { code: 0, stdout, stderr: '' };
        }, user, timeout);
        assert.equal(steps.length, 0);
    }

    await exercise();
    await assert.rejects(exercise({ vpn: report('RealCompanionRemoval') }), /tekitDaemonVpnRecovery=passed/);
    await assert.rejects(exercise({ remove: report('DaemonVpnRecovery') }), /tekitRealCompanionRemoval=passed/);
    await assert.rejects(exercise({ main: 'package:android\npackage:app.tekit' }), /app.tekit is installed for Main User/);
    await assert.rejects(exercise({ primary: base.replace('ABC', 'DEF') }), /changed the Primary APK or work profile pointer/);
    await assert.rejects(exercise({ pointer: 'null' }), /changed the Primary APK or work profile pointer/);
});

test('preinstalls only the target APK for Main User before running the existing APK fixture', async (context) => {
    const directory = runnerTestDirectory(context);
    const target = path.join(directory, 'target.apk');
    writeFileSync(target, 'target');
    const sha256 = await apkSha256(target);
    const options = parseOptions([...aosp28, '--managed-profile-smoke', '--target-apk', target, '--existing-apk']);
    const fixture = '/data/local/tmp/tekit-managed-profile-smoke.apk';
    const deployment = [
        primaryReady.replace(targetSha256, sha256), 'MANAGED_PROFILE_EXISTING_APK_OK user=10',
        'MANAGED_PROFILE_SMOKE_OK user=10 retained=11 primaryVersionCode=110', '',
    ].join('\r\r\n');

    async function exercise({
        users = 'Users:\nUserInfo{0:Owner:13} running', inventory = 'package:android',
        install = 'Performing Streamed Install\nSuccess', installCode = 0, failure, expectedCalls = 7,
    } = {}) {
        const commands = [
            [['shell', 'pm', 'list', 'users'], users],
            [['shell', 'pm', 'list', 'packages', '-u', '--user', '0'], inventory],
            [['install', '--user', '0', target], install, 120_000, installCode],
            [['push', target, fixture], '', 120_000],
            [['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'], ''],
            [['shell', 'input', 'keyevent', 'KEYCODE_MENU'], ''],
            [['shell', 'env', `CLASSPATH=${fixture}`, '/system/bin/app_process', '/system/bin',
                'app.tekit.adb.ManagedProfileSmokeMain', fixture, '--existing-apk'], deployment, options.testTimeout],
        ];
        let calls = 0;
        const adb = async (args, deadline) => {
            assert.ok(calls < commands.length, `Unexpected ADB command ${args.join(' ')}`);
            const [expected, stdout, timeout, code = 0] = commands[calls++];
            assert.deepEqual(args, expected);
            assert.equal(deadline, timeout);
            return { code, stdout, stderr: '' };
        };
        const result = runManagedProfileSmoke(adb, target, options.testApk, options);
        if (failure) await assert.rejects(result, failure);
        else assert.equal(await result, '10');
        assert.equal(calls, expectedCalls);
    }

    await exercise();
    await exercise({ users: 'Users:\nUserInfo{0:Owner:13} running\nUserInfo{10:Work:30}',
        failure: /only Android user 0/, expectedCalls: 1 });
    for (const name of ['app.tekit', 'app.tekit.fixture', 'app.tekit.test', 'app.tekit.daemon.test']) {
        await exercise({ inventory: `package:android\npackage:${name}`,
            failure: { message: `${name} is installed for Main User` }, expectedCalls: 2 });
    }
    await exercise({ install: 'Failure [INSTALL_FAILED_INVALID_APK]',
        failure: /Could not install the target APK for Main User/, expectedCalls: 3 });
    await exercise({ installCode: 1, failure: /install --user 0 .* failed/, expectedCalls: 3 });
});

test('stages and verifies the pinned Primary update around a profile-scoped replacement', async (context) => {
    const directory = runnerTestDirectory(context);
    const target = path.join(directory, 'primary-baseline.apk');
    const updateApk = path.join(directory, 'primary-update.apk');
    writeFileSync(target, 'baseline');
    const baselineSha256 = await apkSha256(target);
    const updateSha256 = 'b'.repeat(64);
    const profileUser = '10';
    const beforePath = '/data/app/app.tekit-abc==/base.apk';
    const afterPath = '/data/app/app.tekit-def==/base.apk';
    const testApk = 'app-debug-androidTest.apk';
    const daemonTestApk = 'daemon-debug-androidTest.apk';
    const testTimeout = 17_000;
    const options = { testTimeout, updateApk, daemonTestApk, updateProductVersion: '3.0.0', updateSha256 };
    const receipt = `tekit-adb: primary-ready user=10 versionCode=110 sha256=${baselineSha256} ` +
        'versionName=tekit productVersion=0.0.1';
    const baseline = [
        'MANAGED_PROFILE_START_INTERRUPTED user=10',
        receipt, 'MANAGED_PROFILE_RELAUNCH_OK user=10', receipt, 'MANAGED_PROFILE_REINSTALL_OK user=10',
        'MANAGED_PROFILE_SMOKE_OK user=10 retained=8 primaryVersionCode=110',
    ].join('\r\r\n');
    const fixture = '/data/local/tmp/tekit-managed-profile-smoke.apk';
    const installedPath = ['shell', 'pm', 'path', '--user', profileUser, 'app.tekit'];
    const mainInventory = ['shell', 'pm', 'list', 'packages', '--user', '0'];
    const testClass = 'app.tekit.primary.update.PrimaryUpdateInstrumentedTest';
    const instrument = (phase, previousPid) => [
        'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r',
        '-e', 'managedProfileUser', profileUser, '-e', 'primaryUpdate', phase,
        '-e', 'updateSha256', updateSha256, '-e', 'updateProductVersion', '3.0.0',
        ...(previousPid ? ['-e', 'previousDaemonPid', previousPid] : []),
        '-e', 'class', testClass,
        'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
    ];
    const passingTest = `${status(0).replace('app.tekit.daemon.SomeTest', testClass)}\r\n${summary}`;
    const marker = (result) => `INSTRUMENTATION_STATUS: tekitPrimaryUpdate=${result}\r\n${passingTest}`;
    const dispatched = [
        'INSTRUMENTATION_STATUS: tekitPrimaryUpdate=real-dispatching',
        'INSTRUMENTATION_STATUS: tekitPreviousDaemonPid=333',
        'INSTRUMENTATION_STATUS_CODE: 2',
        'INSTRUMENTATION_RESULT: shortMsg=Process crashed.',
        'INSTRUMENTATION_CODE: 0',
    ].join('\r\n');

    async function exercise({
        deployment = baseline, staged = marker('staged'), oldPath = `package:${beforePath}`, install = 'Success',
        verified = marker('verified'), mainPackages = 'package:android', handoffError, failure, stoppedAt,
        realUpdate = false, realDispatch = dispatched,
    } = {}) {
        const commands = [
            ['list users', ['shell', 'pm', 'list', 'users'], 'Users:\nUserInfo{0:Owner:13} running'],
            ['push baseline', ['push', target, fixture], '', 120_000],
            ['wake display', ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'], ''],
            ['dismiss keyguard', ['shell', 'input', 'keyevent', 'KEYCODE_MENU'], ''],
            ['deploy baseline', ['shell', 'env', `CLASSPATH=${fixture}`, '/system/bin/app_process', '/system/bin',
                'app.tekit.adb.ManagedProfileSmokeMain', fixture], deployment, testTimeout],
            ['check Main User before update', mainInventory, 'package:android'],
            ['install test', ['install', '--user', profileUser, '-t', testApk], 'Success', 120_000],
            ['push candidate', ['push', updateApk, '/data/local/tmp/tekit-primary-update.apk'], '', 120_000],
            ...(realUpdate ? [
                ['read baseline path', installedPath, oldPath],
                ['start baseline Daemon', ['shell', 'su', '1000', '/system/bin/env', `CLASSPATH=${beforePath}`,
                    '/system/bin/app_process', '/system/bin', 'app.tekit.daemon.DaemonMain', 'daemon', profileUser],
                    '', 2 * testTimeout + 30_000],
                ['dispatch real update', instrument('real-stage'), realDispatch, testTimeout],
                ['read candidate path', installedPath, `package:${afterPath}`],
                ['verify replacement', instrument('real-verify', '333'), marker('real-verified'), testTimeout],
            ] : [
                ['stage', instrument('stage'), staged, testTimeout],
                ['read baseline path', installedPath, oldPath],
                ['replace', ['install', '-r', '--user', profileUser, '-t', updateApk], install, 120_000],
                ['read candidate path', installedPath, `package:${afterPath}`],
                ['verify', instrument('verify'), verified, testTimeout],
            ]),
            ['check Main User after update', mainInventory, mainPackages],
        ];
        let calls = 0;
        let lastCommand;
        const adb = async (args, deadline) => {
            assert.ok(calls < commands.length, `Unexpected ADB command ${args.join(' ')}`);
            const [label, expected, stdout, timeout] = commands[calls++];
            lastCommand = label;
            assert.deepEqual(args, expected, label);
            assert.equal(deadline, timeout, label);
            return { code: 0, stdout, stderr: '' };
        };
        const lock = async (lockAdb, lockApk, lockPath, replace, version) => {
            assert.equal(realUpdate, false);
            assert.equal(lockAdb, adb);
            assert.equal(lockApk, daemonTestApk);
            assert.equal(lockPath, beforePath);
            assert.equal(version, '3.0.0');
            assert.equal(lastCommand, 'read baseline path');
            assert.equal(await replace(), afterPath);
            if (handoffError) throw new Error(handoffError);
        };
        const result = runPrimaryUpdateSmoke(adb, target, testApk, { ...options, realUpdate }, lock);
        if (failure) {
            await assert.rejects(result, failure);
            assert.equal(lastCommand, stoppedAt);
        } else {
            await result;
            assert.equal(calls, commands.length);
        }
    }

    await exercise();
    await exercise({ realUpdate: true });
    await exercise({ realUpdate: true, realDispatch: dispatched.replace('real-dispatching', 'staged'),
        failure: /did not report dispatch through the baseline Daemon/, stoppedAt: 'dispatch real update' });
    await exercise({ deployment: baseline.replaceAll('0.0.1', '3.0.0'),
        failure: /Expected baseline Primary/, stoppedAt: 'deploy baseline' });
    for (const deployment of [baseline.replaceAll('tekit product', 'debug product'),
        baseline.replaceAll('=110', '=111')]) {
        await exercise({ deployment, failure: /deployment receipts/, stoppedAt: 'deploy baseline' });
    }
    await exercise({ staged: passingTest, failure: /tekitPrimaryUpdate=staged/, stoppedAt: 'stage' });
    await exercise({ oldPath: `package:${beforePath}\npackage:/data/app/split.apk`,
        failure: /one installed Primary base APK/, stoppedAt: 'read baseline path' });
    await exercise({ install: 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]',
        failure: /Could not replace the Primary APK/, stoppedAt: 'replace' });
    await exercise({ handoffError: 'lock handoff failed', failure: /lock handoff failed/, stoppedAt: 'read candidate path' });
    await exercise({ verified: marker('staged'), failure: /tekitPrimaryUpdate=verified/, stoppedAt: 'verify' });
    await exercise({ verified: marker('verified').replace('INSTRUMENTATION_STATUS_CODE: 0', 'INSTRUMENTATION_STATUS_CODE: -2'),
        failure: /failed test/, stoppedAt: 'verify' });
    await exercise({ mainPackages: 'package:android\npackage:app.tekit.test',
        failure: /app\.tekit\.test is installed for Main User/, stoppedAt: 'check Main User after update' });
});

test('requires the shared Companion connection, live preferences and Dock dispatch in each scenario', () => {
    const ordinaryOutput = `${status(0)}\r\n${summary}`;
    const vpnReport = 'INSTRUMENTATION_STATUS: tekitVpnSmoke=passed';
    const liveRestart = 'INSTRUMENTATION_STATUS: tekitLiveProfileRestart=passed';
    const vpnOwners = 'INSTRUMENTATION_STATUS: tekitVpnOwners=passed';
    const vpnTraffic = 'INSTRUMENTATION_STATUS: tekitVpnTraffic=passed';
    const lifetime = 'INSTRUMENTATION_STATUS: tekitCompanionSessionLifetime=passed';
    const restartPrepared = 'INSTRUMENTATION_STATUS: tekitCompanionRestartPrepared=passed';
    const mainConsent = 'INSTRUMENTATION_STATUS: tekitMainUserVpnConsent=passed';
    const mainPolicy = 'INSTRUMENTATION_STATUS: tekitMainUserVpnPolicyRetained=passed';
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
    const installRecord = 'INSTRUMENTATION_STATUS: tekitCompanionInstallRecord=passed';
    const commonReports = [reader, vpnPointer, liveSync, connection, dock, installRecord].join('\r\n');
    const profileSession = [profileReport, pointerReport].join('\r\n');
    const duringSync = 'INSTRUMENTATION_STATUS: tekitSaveDuringSync=passed';
    const homeGesture = 'INSTRUMENTATION_STATUS: tekitHomeGesture=passed';
    const binding = 'INSTRUMENTATION_STATUS: tekitLiveAccessibilityBinding=passed';
    const singleQuery = 'INSTRUMENTATION_STATUS: tekitSingleHandoffQuery=passed';
    const revokeDuringSync = 'INSTRUMENTATION_STATUS: tekitRevokeDuringSync=passed';
    const pendingRelease = 'INSTRUMENTATION_STATUS: tekitCompanionReleasePending=passed';
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${profileSession}\r\n${commonReports}\r\n${ordinaryOutput}`, false), /tekitSaveDuringSync=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${profileSession}\r\n${duringSync}\r\n${commonReports}\r\n${ordinaryOutput}`, false), /tekitHomeGesture=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        [profileSession, duringSync, homeGesture, commonReports, ordinaryOutput].join('\r\n'), false),
        /tekitLiveAccessibilityBinding=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        [profileSession, duringSync, homeGesture, binding, commonReports, ordinaryOutput].join('\r\n'), false),
        /tekitSingleHandoffQuery=passed/);
    const profileChecks = [profileSession, duringSync, homeGesture, binding, singleQuery].join('\r\n');
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        [profileChecks, commonReports, ordinaryOutput].join('\r\n'), false),
        /tekitRevokeDuringSync=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        [profileChecks, revokeDuringSync, commonReports, ordinaryOutput].join('\r\n'), false),
        /tekitCompanionReleasePending=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnReport}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitLiveProfileRestart=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnReport}\r\n${liveRestart}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitVpnOwners=passed/);
    const vpnSession = [vpnReport, liveRestart, vpnOwners].join('\r\n');
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnSession}\r\n${commonReports}\r\n${ordinaryOutput}`, true), /tekitVpnTraffic=passed/);
    const vpnChecks = [vpnSession, vpnTraffic, lifetime, restartPrepared, mainConsent, mainPolicy].join('\r\n');
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnSession}\r\n${vpnTraffic}\r\n${commonReports}\r\n${ordinaryOutput}`, true),
        /tekitCompanionSessionLifetime=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        `${vpnSession}\r\n${vpnTraffic}\r\n${lifetime}\r\n${commonReports}\r\n${ordinaryOutput}`, true),
        /tekitCompanionRestartPrepared=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        [vpnSession, vpnTraffic, lifetime, restartPrepared, commonReports, ordinaryOutput].join('\r\n'), true),
        /tekitMainUserVpnConsent=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(
        [vpnSession, vpnTraffic, lifetime, restartPrepared, mainConsent, commonReports, ordinaryOutput].join('\r\n'), true),
        /tekitMainUserVpnPolicyRetained=passed/);
    for (const [vpn, scenario] of [
        [false, [profileChecks, revokeDuringSync, pendingRelease].join('\r\n')],
        [true, vpnChecks],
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
        assert.throws(() => requireCrossProfileInstrumentationSuccess(
            `${reported}\r\n${liveSync}\r\n${connection}\r\n${dock}\r\n${ordinaryOutput}`, vpn),
            /tekitCompanionInstallRecord=passed/);
        assert.doesNotThrow(() => requireCrossProfileInstrumentationSuccess(
            `${scenario}\r\n${commonReports}\r\n${ordinaryOutput}`, vpn));
    }
    const vpnOutput = `${vpnChecks}\r\n${commonReports}\r\n${ordinaryOutput}`;
    const hostPreferences = 'INSTRUMENTATION_STATUS: tekitHostPreferences=passed';
    assert.throws(() => requireCrossProfileInstrumentationSuccess(vpnOutput, true, true), /tekitHostPreferences=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(`${hostPreferences} extra\r\n${vpnOutput}`, true, true),
        /tekitHostPreferences=passed/);
    const hostInstall = 'INSTRUMENTATION_STATUS: tekitHostCompanionInstall=passed';
    const withPreferences = `${hostPreferences}\r\n${vpnOutput}`;
    assert.throws(() => requireCrossProfileInstrumentationSuccess(withPreferences, true, true), /tekitHostCompanionInstall/);
    assert.doesNotThrow(() => requireCrossProfileInstrumentationSuccess(`${hostInstall}\r\n${withPreferences}`, true, true));
    assert.throws(() => requireCrossProfileInstrumentationSuccess(`${vpnReport}\r\r\n${ordinaryOutput}`, false),
        /tekitProfileAvailabilitySmoke=passed/);
    assert.throws(() => requireCrossProfileInstrumentationSuccess(`${vpnReport}\r\n${summary}`, true), /at least one/);
});

test('checks Settings handoff and Home reset across Primary restart or restarts Companion after VPN stops', async () => {
    const profileUser = '13';
    const testTimeout = 17_000;
    const testClass = 'app.tekit.sharing.CrossProfileStatusSharingInstrumentedTest';
    const passingTest = `${status(0).replace('app.tekit.daemon.SomeTest', testClass)}\r\n${summary}`;
    const report = (name) => `INSTRUMENTATION_STATUS: tekit${name}=passed`;
    const common = ['StatusReader', 'VpnPointer', 'LivePreferenceSync', 'ConnectCompanion', 'DockForwarding',
        'CompanionInstallRecord'];
    const vpnReports = ['VpnSmoke', 'LiveProfileRestart', 'VpnOwners', 'VpnTraffic', 'CompanionSessionLifetime',
        'CompanionRestartPrepared', 'MainUserVpnConsent', 'MainUserVpnPolicyRetained'];
    const profileReports = ['ProfileAvailabilitySmoke', 'PrimaryPointer', 'SaveDuringSync', 'HomeGesture',
        'LiveAccessibilityBinding', 'SingleHandoffQuery', 'RevokeDuringSync', 'CompanionReleasePending'];
    const passingRestart = `${report('CompanionRestart')}\r\n${passingTest}`;
    const setupClass = 'app.tekit.sharing.SetupConnectionInstrumentedTest';
    const setupTest = passingTest.replace(testClass, setupClass);
    const setupOnly = `${report('SetupConnection')}\r\n${setupTest}`;
    const passingSetup = `${report('DockSessionLoss')}\r\n${setupOnly}`;
    const passingPending = `${report('FirstSetupPending')}\r\n${setupTest}`;
    const passingConnection = `${report('FirstSetupConnection')}\r\n${setupTest}`;
    const homeClass = 'app.tekit.sharing.DockHomeInstrumentedTest';
    const homeTest = passingTest.replace(testClass, homeClass);
    const passingRemoval = `${report('DockHomeRemoval')}\r\n${homeTest}`;
    const passingHomeRestart = `${report('DockHomeRestart')}\r\n${homeTest}`;
    const primaryRun = (name, test, flag, reply) => [name, [
        'shell', 'am', 'instrument', '--user', profileUser, '-w', '-r',
        '-e', 'managedProfileUser', profileUser, '-e', flag, 'true',
        '-e', 'class', test, 'app.tekit.test/androidx.test.runner.AndroidJUnitRunner',
    ], reply, testTimeout];
    const stop = ['shell', 'am', 'force-stop', '--user', '0', 'app.tekit'];
    const broadcast = (action) => [
        'shell', 'am', 'broadcast', '--user', profileUser, '-a', `app.tekit.test.${action}_VPN_SMOKE`,
        '-n', 'app.tekit/.sharing.testfixture.VpnPolicySmokeReceiver',
    ];
    const broadcastOk = 'Broadcast completed: result=-1';
    const on = `${broadcastOk}, data="wanted=true readiness=READY service=Running connected=false"\r\r\n`;
    const off = `${broadcastOk}, data="wanted=false readiness=INACTIVE service=Stopped connected=false"\r\n`;

    async function exercise({
        vpnSmoke = true, hostInstall = false, omitPrepared = false, delayedTransitions = false, onReply = on,
        disableReply = broadcastOk, offReply = off, restartReply = passingRestart, restartCode = 0, failure, stoppedAt,
        setupReply = passingSetup, removalReply = passingRemoval, homeRestartReply = passingHomeRestart,
        pendingReply = passingPending, connectionReply = passingConnection,
        hostPendingReply = `${report('HostCompanionPending')}\r\n${setupTest}`,
    } = {}) {
        const start = ['shell', 'am', 'instrument', '--user', '0', '-w', '-r', '-e', 'managedProfileUser', profileUser,
            ...(vpnSmoke ? ['-e', 'vpnSmoke', 'true'] : ['-e', 'profileAvailabilitySmoke', 'true']),
            ...(hostInstall ? ['-e', 'hostInstall', 'true'] : []),
        ];
        const target = ['-e', 'class', testClass, 'app.tekit.test/androidx.test.runner.AndroidJUnitRunner'];
        const reports = [
            ...common, ...(vpnSmoke ? vpnReports : profileReports), ...(hostInstall ? ['HostPreferences', 'HostCompanionInstall'] : []),
        ].filter((name) => !omitPrepared || name !== 'CompanionRestartPrepared');
        const initial = [...reports.map(report), passingTest].join('\r\n');
        const commands = [
            ...(hostInstall ? [primaryRun('host record', setupClass, 'hostCompanionPending', hostPendingReply)] : []),
            ['initial', [...start, ...target], initial, testTimeout],
            ['force-stop', stop, '', 10_000],
            ...(vpnSmoke ? [
                ...(delayedTransitions ? [['waiting for disconnect', broadcast('READ'),
                    on.replace('connected=false', 'connected=true')]] : []),
                ['read running', broadcast('READ'), onReply],
                ['disable', broadcast('DISABLE'), disableReply, 10_000],
                ...(delayedTransitions ? [['waiting for VPN stop', broadcast('READ'),
                    off.replace('service=Stopped', 'service=Running')]] : []),
                ['read stopped', broadcast('READ'), offReply],
                ['restart', [...start, '-e', 'companionRestart', 'true', ...target], restartReply, testTimeout, restartCode],
            ] : [
                primaryRun('setup', setupClass, 'setupConnectionSmoke', setupReply),
                primaryRun('home removal', homeClass, 'dockHomeSmoke', removalReply),
                primaryRun('home restart', homeClass, 'dockHomeRestart', homeRestartReply),
                primaryRun('pending setup', setupClass, 'prepareFirstSetupSmoke', pendingReply),
                primaryRun('first connection', setupClass, 'firstSetupConnectionSmoke', connectionReply),
            ]),
        ];
        let calls = 0;
        let lastCommand;
        const adb = async (args, deadline) => {
            assert.ok(calls < commands.length, `Unexpected ADB command ${args.join(' ')}`);
            const [label, expected, stdout, timeout, code = 0] = commands[calls++];
            lastCommand = label;
            assert.deepEqual(args, expected, label);
            if (timeout === undefined) {
                assert.ok(deadline >= 1 && deadline <= 10_000, `${label} must have a bounded ADB deadline`);
            } else {
                assert.equal(deadline, timeout, label);
            }
            return { code, stdout, stderr: '' };
        };
        const result = runCrossProfileSmoke(adb, profileUser, { vpnSmoke, hostInstall, testTimeout });
        if (failure) {
            await assert.rejects(result, failure);
            assert.equal(lastCommand, stoppedAt);
        } else {
            await result;
            assert.equal(calls, commands.length);
        }
    }

    await exercise({ vpnSmoke: false });
    await exercise({ vpnSmoke: false, setupReply: passingTest, failure: /tekitSetupConnection=passed/, stoppedAt: 'setup' });
    await exercise({ vpnSmoke: false, setupReply: setupOnly, failure: /tekitDockSessionLoss=passed/, stoppedAt: 'setup' });
    await exercise({ vpnSmoke: false, removalReply: homeTest, failure: /tekitDockHomeRemoval=passed/,
        stoppedAt: 'home removal' });
    await exercise({ vpnSmoke: false, homeRestartReply: passingRemoval, failure: /tekitDockHomeRestart=passed/,
        stoppedAt: 'home restart' });
    await exercise({ vpnSmoke: false, pendingReply: passingSetup, failure: /tekitFirstSetupPending=passed/,
        stoppedAt: 'pending setup' });
    await exercise({ vpnSmoke: false, connectionReply: passingPending, failure: /tekitFirstSetupConnection=passed/,
        stoppedAt: 'first connection' });
    await exercise({ delayedTransitions: true });
    await exercise({ hostInstall: true });
    await exercise({ hostInstall: true, hostPendingReply: passingPending,
        failure: /tekitHostCompanionPending=passed/, stoppedAt: 'host record' });
    await exercise({ omitPrepared: true, failure: /tekitCompanionRestartPrepared=passed/, stoppedAt: 'initial' });
    await exercise({ onReply: `${on}${on}`, failure: /READ did not return a successful ordered result/,
        stoppedAt: 'read running' });
    await exercise({ disableReply: 'Broadcast completed: result=0, data="intent-not-saved"',
        failure: /DISABLE did not return a successful ordered result\n.*intent-not-saved/, stoppedAt: 'disable' });
    await exercise({ offReply: broadcastOk, failure: /READ did not return a successful ordered result/,
        stoppedAt: 'read stopped' });
    await exercise({ restartReply: passingTest, failure: /tekitCompanionRestart=passed/, stoppedAt: 'restart' });
    await exercise({ restartReply: passingRestart.replace('INSTRUMENTATION_CODE: -1', 'INSTRUMENTATION_CODE: 0'),
        failure: /did not finish successfully/, stoppedAt: 'restart' });
    await exercise({ restartCode: 1, failure: /Companion restart instrumentation exited with 1/, stoppedAt: 'restart' });
});

test('requires the install result and the corresponding uninstall or offline UI and Outside Apps checks', () => {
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
        if (confirmed) {
            assert.throws(() => requireProfileInstallInstrumentationSuccess(complete, true), /tekitInstallRecreation/);
            complete = `INSTRUMENTATION_STATUS: tekitInstallRecreation=passed\r\n${complete}`;
        } else {
            assert.throws(() => requireProfileInstallInstrumentationSuccess(complete, false), /tekitFilesDock/);
            complete = `INSTRUMENTATION_STATUS: tekitFilesDock=passed\r\n${complete}`;
            assert.throws(() => requireProfileInstallInstrumentationSuccess(complete, false), /tekitFloatingDock/);
            complete = `INSTRUMENTATION_STATUS: tekitFloatingDock=passed\r\n${complete}`;
            assert.throws(() => requireProfileInstallInstrumentationSuccess(complete, false), /tekitOutsideActions/);
            complete = `INSTRUMENTATION_STATUS: tekitOutsideActions=passed\r\n${complete}`;
            const host = `INSTRUMENTATION_STATUS: tekitUnreadablePrimary=staged\r\n${complete}`;
            assert.throws(() => requireProfileInstallInstrumentationSuccess(host, false, true), /tekitCompanionOptOut/);
            const optOut = 'INSTRUMENTATION_STATUS: tekitCompanionOptOut=passed';
            assert.throws(() => requireProfileInstallInstrumentationSuccess(
                `${optOut}\r\n${complete}`, false, true), /tekitUnreadablePrimary/);
            assert.doesNotThrow(() => requireProfileInstallInstrumentationSuccess(
                `${optOut}\r\n${host}`, false, true));
        }
        assert.doesNotThrow(() => requireProfileInstallInstrumentationSuccess(complete, confirmed));
        assert.throws(() => requireProfileInstallInstrumentationSuccess(`${report}\r\n${summary}`, confirmed), /at least one/);
    }
});

test('single-user App instrumentation requires the remote handshake, setup reply and dispatch checks', () => {
    const appRunner = 'app.tekit.test/androidx.test.runner.AndroidJUnitRunner';
    const passed = `${status(0)}\r\n${summary}`;
    const handshake = 'INSTRUMENTATION_STATUS: tekitDaemonHandshake=passed';
    const setup = 'INSTRUMENTATION_STATUS: tekitCompanionSetupReply=passed';
    const partial = 'INSTRUMENTATION_STATUS: tekitCompanionPartialSetup=passed';
    const dispatch = 'INSTRUMENTATION_STATUS: tekitDaemonDispatch=passed';
    assert.equal(standaloneInstrumentationCount(passed, runner), 1);
    assert.throws(() => standaloneInstrumentationCount(`${setup}\n${passed}`, appRunner), /tekitDaemonHandshake/);
    assert.throws(() => standaloneInstrumentationCount(`${handshake}\n${passed}`, appRunner), /tekitCompanionSetupReply/);
    assert.throws(() => standaloneInstrumentationCount(`${handshake}\n${setup}\n${summary}`, appRunner), /at least one/);
    const replies = `${handshake}\r\r\n${setup}`;
    assert.throws(() => standaloneInstrumentationCount(`${replies}\n${dispatch}\n${passed}`, appRunner),
        /tekitCompanionPartialSetup/);
    assert.throws(() => standaloneInstrumentationCount(`${replies}\n${partial}\n${passed}`, appRunner), /tekitDaemonDispatch/);
    assert.equal(standaloneInstrumentationCount(`${replies}\n${partial}\n${dispatch}\n${passed}`, appRunner), 1);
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
