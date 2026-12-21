# Android emulator tests

Run the [emulator runner](../../tools/emulator/run.js) from the project root. It requires Node.js 20 or later, Android SDK Emulator and Platform Tools, and a locally configured AVD. The runner resolves the SDK from `--sdk`, `ANDROID_HOME`, `ANDROID_SDK_ROOT`, or `sdk.dir` in `local.properties`, in that order. [Build setup](build.md)

| AVD | System image | Coverage |
| --- | --- | --- |
| `tekit28_aosp` | Android 9 / API 28, pure AOSP `x86_64` (`system-images;android-28;default;x86_64`) | Primary emulator for Android 9 smoke and instrumentation. |
| `tekit28_test` | Android 9 / API 28, Google APIs `x86_64` | Secondary Android 9 emulator for Google APIs image differences. |
| `tekit36` | API 36 | Boot and instrumentation checks for platform version differences. |

The examples assume the AOSP image is installed and its AVD is named `tekit28_aosp`. If you configured the AVD in an isolated directory, set `ANDROID_AVD_HOME` in the PowerShell process that runs the tests. This example uses an AVD configured under `develop/tmp/aosp28-avd`.

```powershell
$env:ANDROID_AVD_HOME = (Resolve-Path 'develop/tmp/aosp28-avd').Path
```

<a id="启动检查"></a>

## Boot checks

Run one emulator at a time. The runner launches a headless, read-only instance with software graphics and snapshots disabled. It checks the assigned serial and reported AVD name, Android boot completion, API level and package manager readiness. On API 28 it reports the ABI and build fingerprint. For `tekit28_aosp` it also requires `x86_64`, `com.android.packageinstaller` in Main User, and a Main User package list without Google Play Services.

```powershell
node tools/emulator/run.js --avd tekit28_aosp --smoke
node tools/emulator/run.js --avd tekit28_test --smoke
node tools/emulator/run.js --avd tekit36 --smoke
```

Both API 28 AVDs initialize fresh user data from the system image under `develop/tmp/emulator-userdata-*` on each run. Allow enough disk space for a full data partition and time for its initialization. The runner stops its own emulator process tree, then removes the temporary user data.

For smoke runs alongside development, record the source revision and working changes that produced the APKs. If another build could replace the inputs, copy all APKs for the run to a dedicated directory under `develop/tmp/` and pass those paths to the runner. Record the image and API level with the results.

`--boot-timeout` defaults to 240 seconds. A boot timeout exits nonzero and reports the last boot check and available emulator logs. If ADB stays offline on Windows with WHPX, let the runner exit and use `adb devices -l` to confirm that the previous serial has disappeared before starting another instance. Preserve the failure output and serial if the emulator repeatedly freezes.

<a id="运行设备侧测试"></a>

## Daemon tests

The Android 9 lock handoff test runs two short-lived instances of [DaemonLockSmokeMain](../../daemon/src/androidTest/kotlin/app/tekit/daemon/DaemonLockSmokeMain.kt) using the emulator's `su 1000`. Both processes verify the Android version, emulator hardware, ABI and UID. The test uses the production lock, handoff, lifecycle and bridge connection with an inert session token. It runs independently of the device services in `DaemonRuntime`.

In the standalone lock test, the holder runs a [setup dispatch check](../../daemon/src/androidTest/kotlin/app/tekit/daemon/DaemonSetupSmoke.kt) before reporting readiness. It calls `DaemonServer` locally with synthetic sessions. Missing and Companion callers must fail, as must a Primary replaced by another session with the same UID during gate acquisition. `CompanionSetupFlow` runs with in-memory device operations. A matching package without a Companion attachment must yield a confirmed installation and a setup failure. A retry with the expected attachment succeeds. Both paths must clear the journal and release the gate.

The holder publishes its session, enters an exclusive operation and listens for a yield request. The successor must encounter contention before requesting the same abstract socket. On yield the holder checks that cleanup withdraws and releases the session once, that the exclusive gate stays closed and that the process can exit successfully. The [host runner](../../tools/emulator/daemon-lock.js) requires `DAEMON_LOCK_SETUP_VERIFIED` before readiness in the standalone test and a version marker in the update test. It then checks readiness, cleanup and yield in order, followed by successful acquisition by the successor. Either process exiting with an error fails the run.

```powershell
.\gradlew.bat :daemon:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_aosp --daemon-lock-smoke `
  --test-apk daemon/build/outputs/apk/androidTest/debug/daemon-debug-androidTest.apk
```

Use `--test-apk` and `--runner` for standalone instrumentation on any AVD in the matrix. Add `--target-apk <file>` if the target app needs a separate APK. `--test-timeout` defaults to 180 seconds per device test invocation and 270 seconds for `--vpn-smoke`, which exercises both users and process restarts. The runner prints the instrumentation output and requires a successful run with at least one passing case.

```powershell
.\gradlew.bat :daemon:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_aosp `
  --test-apk daemon/build/outputs/apk/androidTest/debug/daemon-debug-androidTest.apk `
  --runner app.tekit.daemon.test/androidx.test.runner.AndroidJUnitRunner
```

The app list tests use Android pipes for GZIP decoding, upload limits and file descriptor lifecycle. The catalogue tests use Android `ContentValues`, `MatrixCursor` and an in-memory Provider test double to cover sync planning, writes, retention of tekit's own entry, failure retries and cursor fields. The test double keeps OEM operations local to the test.

The [density trial tests](../../daemon/src/androidTest/kotlin/app/tekit/daemon/system/DisplayDensityTest.kt) use an in-memory display with the production 10-second timer. They check rollback after a failed replacement or cancellation, retry after a failed timed restore and baseline measurement during a trial. The test supplies density readings and records writes locally. It leaves the emulator's display density unchanged.

On Android 9, the [instance lock test](../../daemon/src/androidTest/kotlin/app/tekit/daemon/DaemonLockInstrumentedTest.kt) binds the Daemon lock socket from an ordinary test UID. It checks that a probe produces only EOF, a handoff sends `0x59` once, and takeover times out while the holder keeps the lock. Binding failure fails the test. This case covers contention and timeout. A successful handoff requires a peer with the system UID.

<a id="android-9-工作资料建置"></a>

## Android 9 Managed Profile deployment

`--managed-profile-smoke` uses a fresh temporary data partition on either API 28 AVD. The runner requires Main User to be Android's only user at entry. The [Debug device fixture](../../bootstrap/src/debug/kotlin/app/tekit/adb/ManagedProfileSmokeMain.kt) requires the ADB shell UID, an Android 9 `x86_64` emulator, no lock-screen credential, an empty work profile pointer and a clean package inventory. The [existing APK scenario](#android-9-existing-apk) preinstalls the debug APK in Main User before invoking the fixture.

```powershell
.\gradlew.bat :app:assembleDebug
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk
```

The fixture invokes the shared Bootstrap deployment code. It exercises the deployment lock and WakeLock, Main User checks, profile creation, APK installation, Profile Owner registration, deployment grants and the Primary readiness receipt. It compares the profile's system packages with the image inventory and the 14-entry work profile system package keep list. It also checks that the profile's install restriction and installation-source AppOp stay the same across the grants. OEM reinstall preparation is a no-op. The fixture checks that deployment calls it once for a reinstall on the same profile and skips it for a new profile. The run ends without starting Daemon. [Bootstrap implementation](bootstrap-helper.md)

With tekit installed only in the Managed Profile, the fixture runs Bootstrap's package preflight from Main User. It requires the shared base APK to pass with its actual SHA-256 and fail with one changed digit. This checks package visibility across users even when Android reports no local installation.

For the default deployment-only and in-profile install scenarios, the Debug fixture interrupts Bootstrap at the first profile start. It checks the saved pointer, tekit Profile Owner, active admin and uninitialized profile. A new deployment then uses the installed Primary APK in the same user. The fixture checks three Settings launches.

1. Finish starting the profile, pass the Base64-encoded config `{"autoActivation":false}` and wait for Settings readiness.
2. Relaunch Settings while it is in the foreground and wait for the new request's receipt.
3. Read back the profile pointer, reinstall the same APK with config `{}`, verify the version and deployment grants, and wait for the new readiness receipt.

The runner requires one `MANAGED_PROFILE_START_INTERRUPTED` marker for the selected user before the initial `primary-ready` receipt, followed by `MANAGED_PROFILE_RELAUNCH_OK`, the reinstall `primary-ready` receipt and `MANAGED_PROFILE_REINSTALL_OK`. Each receipt requires Android version code `110` and name `tekit`. The runner matches the user and version code to `MANAGED_PROFILE_SMOKE_OK`, requires matching product versions across receipts, and checks each receipt's SHA-256 against the target APK. The cross-profile scenarios deploy once, then check the original profile's pointer, authority and availability. Cross-profile and in-profile install scenarios check that tekit is absent from Main User before instrumentation setup.

## Android 9 existing APK

Use `--existing-apk` with the deployment APK alone to test [shared package code](bootstrap-helper.md#资料指针).

```powershell
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke --existing-apk `
  --target-apk app/build/outputs/apk/debug/app-debug.apk
```

The runner installs the test APK in Main User on the disposable image. The fixture checks its digest against the staged APK, then starts a single deployment with automatic Activation off. Bootstrap uses Android's existing package for the new profile. Primary must report the same base APK path. The fixture checks that Main User keeps its UID, package version, install and update timestamps, and has no tekit management role. The fixture also opens an empty profile install session and simulates a failure before wrapping its Binder. It checks that Android removes the session without a commit. The runner requires `MANAGED_PROFILE_EXISTING_APK_OK` for the target profile after the deployment receipt and before `MANAGED_PROFILE_SMOKE_OK`.

## Android 9 locked-screen deployment check

Add `--locked-preflight` to the deployment-only run. The runner enables swipe lock on the temporary partition and puts the display to sleep.

```powershell
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke --locked-preflight `
  --target-apk app/build/outputs/apk/debug/app-debug.apk
```

The fixture requires a running Main User with unlocked storage and the keyguard showing. It calls the same deployment code and expects the lock-screen rejection. The pointer must stay empty and the tekit package must stay absent. The runner requires a single `MANAGED_PROFILE_LOCKED_OK user=0` marker, no readiness receipt and only Main User in Android's user list. It then dismisses the credential-free keyguard and runs deployment, relaunch and reinstall on the same instance.

<a id="android-9-域内安装受限"></a>

## Android 9 work profile install policy rejection

Build these three APKs with the same debug signature for both in-profile install scenarios. The [install fixture](../../tools/emulator/install-fixture/src/main/AndroidManifest.xml) has no code, components or permissions. Run `--blocked-install-apk`, `--confirmed-install-apk` and `--vpn-smoke` in separate sessions.

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :install-fixture:assembleDebug
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --blocked-install-apk tools/emulator/install-fixture/build/outputs/apk/debug/install-fixture-debug.apk
```

The runner stages the fixture and runs the [install test](../../app/src/androidTest/kotlin/app/tekit/primary/apps/ProfileInstallInstrumentedTest.kt) inside the Managed Profile. Primary is an unaffiliated Profile Owner with Daemon disconnected. The test reads Primary's product record and requires the saved automatic Activation preference to be off. The profile must have `DISALLOW_INSTALL_UNKNOWN_SOURCES` and tekit must lack installation-source authorization. The install request must fail at that restriction before the confirmation callback, and the fixture must be absent from Android's package service and My Apps.

The same test checks offline app management and Dock. My Apps offers package selection and uninstall, and Outside Apps and System Apps show the Daemon notice and disable their actions. Dock opens directly to the local app grid with the console entry and without recent task controls. The Files test checks the Tekit root and opens Dock from its shortcut. It uses the Files UI when a system Files activity can open the root and otherwise opens the document through its production `ACTION_VIEW` entry. The [floating Dock test](../../app/src/androidTest/kotlin/app/tekit/dock/FloatingDockSmoke.kt) changes the overlay AppOp in the disposable profile, checks that the button follows permission changes, opens the local Dock, and checks that the button returns on Back and disappears when switched off. It restores the initial mode and AppOp. The runner requires passing instrumentation, `tekitProfileInstall=blockedByPolicy`, `tekitOfflineUi=passed`, `tekitFilesDock=passed` and `tekitFloatingDock=passed`. It also checks that Main User has neither tekit nor the fixture. [DockFilesSmoke.kt](../../app/src/androidTest/kotlin/app/tekit/dock/files/DockFilesSmoke.kt)

The [Outside Apps test](../../app/src/androidTest/kotlin/app/tekit/primary/apps/OutsideAppsSmoke.kt) then opens the verified fixture in 域外应用. A local Daemon fixture answers version queries and records the two user actions. 登记 MDM 目录 must send only the catalogue write. After returning to the preview, 安装 must send the fixture APK through the install descriptor without another catalogue write. The fixture withdraws the row while continuing to report the installed version. The list must display the version and the missing registration together. The runner requires `tekitOutsideActions=passed`. The simulated install leaves the fixture absent from both Android users.

### Host installer and Bootstrap

Add `--host-install` to the blocked-install command to exercise the [Node installer](../../boot/installer/index.js) and [BootstrapMain](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) on a fresh Android 9 `x86_64` emulator. The runner binds the installer to its reserved serial and requires shell UID 2000, an empty deployment pointer and an image without the OEM engineering package.

1. The runner sets `tekit_managed_profile_user` to a malformed value. Bootstrap must reject it without emitting a readiness receipt, changing the pointer, creating a user or installing tekit.
2. The runner points `tekit_managed_profile_user` at an absent user and runs the installer with `installCompanion` set to `false` and `appConfig` set to `{"autoActivation":false}`. Bootstrap must replace the pointer with the new profile's ID. The installer stages the APK and JSON file, launches Bootstrap and checks the installed APK digest against its local file. The runner requires deployment on the reserved serial, a valid Managed Profile user ID and the expected failure of optional Daemon assistance.
3. The in-profile test checks that Primary saved `MANUAL_ONLY` and the activation preference, cleared `installerConfigPending` and left Companion installation unconfirmed. While the Outside Apps test exchanges requests with its simulated Daemon, the Daemon must receive zero `companion.setup` requests. The runner requires `tekitCompanionOptOut=passed`. The blocked-install scenario without `--host-install` checks the default `PENDING` intent and exactly one setup request.
4. The test sets aside the valid fixture record and stages malformed JSON in its place. The runner stops the test profile's App process. The Debug fixture calls `PrimaryStartup.open()` on the same profile and requires a matching preparation failure. A timeout or any `primary-ready` output fails the test.
5. [Primary startup instrumentation](../../app/src/androidTest/kotlin/app/tekit/primary/bootstrap/UnreadablePrimaryInstrumentedTest.kt) opens Settings in a fresh process with a different product version in the request. The window must finish without a receipt. A matching request must report the preparation error and withhold shared preferences. The test checks the malformed bytes and restores the valid fixture record. The runner requires `tekitUnreadablePrimary=staged`, `MANAGED_PROFILE_PREPARATION_FAILED_OK` for the selected user and `tekitUnreadablePrimary=preserved`.
6. The fixture temporarily substitutes an empty directory for the saved record and reports `tekitTransientRead=staged`. A fresh process opens Settings and verifies that the read error withholds preferences and the startup receipt. The test restores the saved bytes and reopens Settings in that same process with a fresh request. It requires the saved preferences, a matching receipt, clearance of the load error and a byte-for-byte match with the original file before reporting `tekitTransientRead=recovered`.
7. Instrumentation delivers a mismatched product version to the visible Settings instance. Its ready receipt must remain available. A fresh matching request must withdraw that receipt immediately. A request containing only the Android version code in the version field must leave the accepted Intent and its pending result intact. After the replacement receipt arrives, the first must remain unavailable and the product record must match the saved bytes. The runner checks for `tekitStartupReceipt=replaced`.
8. The runner starts Daemon from Primary's installed Debug APK as UID 1000 on the disposable emulator. The in-profile test waits for Primary's real Daemon session and installs the same fixture through My Apps' runtime operation while the local install-source restriction stays in place. The test requires the fixture's install allowlist entry, package version and My Apps inventory entry. It then requests profile deletion through Primary. The runner requires `tekitProfileInstall=installedThroughDaemon`, a deletion confirmation from the attached Daemon PID, clean Daemon exit, absence of the profile and a cleared pointer. It checks that the fixture stays absent from Main User.

<a id="android-9-域内安装确认"></a>

## Android 9 install, uninstall and reinstall in My Apps

Run the same three Debug APKs in a fresh Managed Profile.

```powershell
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --confirmed-install-apk tools/emulator/install-fixture/build/outputs/apk/debug/install-fixture-debug.apk
```

The work profile system package keep list retains `com.android.packageinstaller` on the AOSP image. On the Google APIs image, the runner restores `com.google.android.packageinstaller` in the disposable Managed Profile after checking the retained packages. The runner requires the expected installer to be enabled and installed as a system app. Instrumentation checks its install permission and targets only the expected system package for installation and removal confirmation.

The test checks the fixture's signature, package, label, version and empty component and permission declarations. The unaffiliated Profile Owner temporarily clears only the install-source restriction it owns and restores it on exit. Restrictions from another authority fail the test. With the English system UI, UI Automator selects tekit as an installation source through Android Settings, then verifies the installer and fixture label before confirming. [Work profile install policy](../primitives/03-install.md#工作资料的安装策略)

With Daemon offline, the test opens the same file URI in [both install windows](../../app/src/main/kotlin/app/tekit/InstallActivity.kt). `OutsideInstallActivity` offers Open tekit and hides installation and MDM registration. `InstallActivity` offers installation and hides the other two actions.

The test checks the fixture label, package and version, selects Install in tekit and recreates the activity while Android's confirmation is visible. The same prompt must stay open. After one cancellation, the replacement window must show cancellation and offer Retry. The fixture must be absent from both Android's package service and My Apps. The test selects Retry and confirms in Android's installer. Both tekit's success screen and the package manager must report the installation. The runner requires `tekitInstallRecreation=passed`.

The test then removes the fixture from My Apps and verifies that the package is absent. It reinstalls the fixture through [`ProfileInstall.install`](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileInstall.kt) with the original Settings task in the background. After system confirmation, the same activity must list the fixture and show no uninstall failure. The runner requires passing instrumentation, `tekitProfileInstall=confirmedByUser` and `tekitProfileUninstall=passed`. It verifies that the fixture is installed in the Managed Profile and that Main User has neither tekit nor the fixture.

## Primary replacement with fixed Android metadata

The baseline and candidate use the same debug signing key, package name, Android version code `110` and version name `tekit`. The [baseline build](../../tools/emulator/update-baseline.init.gradle) sets the product version to `0.0.1` for one debug assembly. Save that APK before building the candidate with the product version from the [version catalog](../../gradle/libs.versions.toml).

```powershell
.\gradlew.bat --init-script tools/emulator/update-baseline.init.gradle :app:assembleDebug
if ($LASTEXITCODE) { throw 'Baseline assembly failed' }
$pair = New-Item -ItemType Directory -Path "develop/tmp/update-$(Get-Date -Format yyyyMMdd-HHmmss)"
Copy-Item app/build/outputs/apk/debug/app-debug.apk "$($pair.FullName)/baseline.apk"
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :daemon:assembleDebugAndroidTest
if ($LASTEXITCODE) { throw 'Candidate assembly failed' }
Copy-Item app/build/outputs/apk/debug/app-debug.apk,app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk,daemon/build/outputs/apk/androidTest/debug/daemon-debug-androidTest.apk $pair.FullName
$version = (Select-String -Path gradle/libs.versions.toml -Pattern '^tekitProductVersion = "([^"]+)"').Matches[0].Groups[1].Value
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke `
  --target-apk "$($pair.FullName)/baseline.apk" --test-apk "$($pair.FullName)/app-debug-androidTest.apk" `
  --update-apk "$($pair.FullName)/app-debug.apk" --update-product-version $version `
  --daemon-test-apk "$($pair.FullName)/daemon-debug-androidTest.apk"
```

The [Primary test](../../app/src/androidTest/kotlin/app/tekit/primary/update/PrimaryUpdateInstrumentedTest.kt) passes a compressed update archive to the production updater. A test endpoint checks the saved target product version and APK stream and simulates a lost reply. The baseline must retain the original update target on disk and in memory, reject a second submission before dispatch, and report the pending phase in Maintenance even though its Android version code matches the target. The runner replaces the package in the Managed Profile through ADB, then starts a fresh Primary process. Verification requires the candidate's running product version, exact APK bytes, completed update record and the configuration saved before replacement. Both processes must show the candidate product version in the Maintenance summary.

The [instance lock test](../../tools/emulator/daemon-lock.js) loads Daemon code from each installed base APK and checks both product versions. The holder uses [Lifecycle.restartAfterReply](../../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt) to start a pending handoff after the reply window. Its start callback signals the runner to replace the package and start the successor. The successor must request the lock while that handoff is pending. The holder checks that the second reply window elapses before cleanup and that the App session is released exactly once. The runner substitutes for the OEM installer and the production child process launcher.

Add `--real-update` to the same invocation to run the production Primary update and Daemon handoff on a fresh instance. The runner starts the baseline Daemon as UID 1000. Primary submits the candidate through `update.install`, and Android can end Primary before the reply. The runner requires the production stage marker and a changed installed APK path. A fresh Primary then verifies the exact candidate APK, the saved `COMPLETE` record and a ready candidate-version Daemon with a different PID. This scenario uses the Managed Profile's Android package installer. [Real update runner](../../tools/emulator/primary-update.js)

## Android 9 cross-profile bridge

Before connecting, the test launches Companion from its Main User launcher entry. It checks that the connection page is in the foreground, preferences are hidden and the VPN is disconnected.

Attach the App test APK to the managed profile run. Bootstrap opens Primary Settings and waits for the startup receipt. The runner checks that Main User has no tekit installation, makes the same Debug APK available there and runs the cross-profile instrumentation. The test requires an ordinary Main User installation with an active `COMPANION` runtime in `FORWARDER` mode. After verifying the isolated profile, it uses the Debug fixture to turn off the VPN and checks that it has stopped before connecting Companion. Automatic Activation starts on with the default deployment and off with the [host installer](#host-installer-and-bootstrap).

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

[Cross-profile instrumentation](../../app/src/androidTest/kotlin/app/tekit/sharing/CrossProfileStatusSharingInstrumentedTest.kt) connects Companion from Primary's Network page with the saved VPN switch off. The test checks that both sides connect, Companion persists exactly one qualified URI, and the Provider returns the same Binder that supplies Companion's live snapshot. A fresh read must return both preferences for the current session and no values for a missing or incorrect nonce. The default scenario also checks that a replacement session rejects the prior nonce while retaining the URI. The preference page shows both values from the live snapshot.

Before connecting, Companion's VPN page must show that the switch value is unknown and hide the policy and service rows. Once connected with the switch off, the page must show both rows and a stopped service. Both states keep VPN start and recovery controls hidden.

The default scenario saves automatic Activation as off through the Debug fixture during the reverse Binder callback. It checks that the pending sync reply includes the saved change and reports `tekitSaveDuringSync=passed`. The VPN scenario with default deployment changes it from Primary's status page while Daemon is offline. Both require Companion to observe the saved change on the original Binder and URI. The host installer scenario checks the saved off value throughout the VPN test. These checks cover preference synchronization. Automatic Activation itself requires separate verification.

In the default scenario, stopping the Managed Profile makes its preferences unavailable and the old Binder dies. After unlock, the visible page recovers and the original URI provides a fresh Binder. Pointing tekit at another user ID hides the preferences, blocks Provider and Binder reads and sends open Primary windows to the read-only reinstall page. The test also checks a launch during the mismatch and verifies that restoring the pointer makes Primary and the same Binder usable again. With the connection established and the service off, a pointer mismatch disconnects Companion and clears its live snapshot until the pointer recovers.

Both scenarios disconnect from Companion and from Primary. Disconnect clears the persisted URI permission and live snapshot, and reads through the old Binder fail with `SecurityException`. Connecting again issues a fresh URI and Binder.

The default scenario holds a reverse Binder callback open while the user disconnects in Primary. When the callback returns, the pending sync must yield no preferences. The runner requires `tekitRevokeDuringSync=passed`.

With Daemon offline, both cross-profile scenarios send a Dock request through Companion's live connection while Home mode is off. Primary must return `false` and Companion must retain the same session and both preferences. A Main User launcher tap from Primary Settings must then open Companion's connection page and show both live preferences. A Debug fixture selects Home mode in Primary. The default scenario saves Main User's Android Assistant setting, selects tekit, and presses and holds the SystemUI Home button. If the button is absent, UI Automation sends a Home key down, long-press repeat and key up. The VPN scenario launches the Assistant activity explicitly.

Both routes must open the Managed Profile Dock directly to the local app grid with the console entry and no recent task controls. Back must return to the original Primary window. The default scenario restores and checks the original Assistant setting before reporting `tekitHomeGesture=passed`. After Primary revokes the grant, a Dock call on the old Binder with its session nonce must throw `SecurityException`, and another Main User Assistant request must leave Dock closed.

Before the first connection, Primary's Status page hides the accessibility service and repair action. Network shows an unconfirmed installation and a disabled install action. The first connection confirms installation and hides setup. After disconnecting, the test restarts the Managed Profile with the grant revoked and opens Primary Settings to load the saved record. Status must show an unknown service binding and hide repair while Android configuration is unknown. Network must show the saved confirmation and a disabled reinstall action before the next connection. Installation and reinstallation require a ready Daemon session. The runner requires `tekitCompanionInstallRecord=passed` for these checks.

During the first handoff, the default Android 9 scenario counts Provider queries from Companion's `queryPrimary` call site using IPC tracing on the disposable emulator. It requires exactly one query from the Connect tap through the first live preferences. The test stops tracing and removes its temporary dump before checking the Provider directly. The runner requires `tekitSingleHandoffQuery=passed`.

The default scenario simulates the accessibility service lifecycle inside Companion with Android accessibility settings untouched. Primary's Status page must show a disconnect when service initialization throws and a connection when a later initialization succeeds. Both updates must arrive on the same cross-profile connection. The test then replaces the session and checks that Primary follows the binding through the replacement and subsequent unbind. The runner requires `tekitLiveAccessibilityBinding=passed`.

Both scenarios also require `tekitLivePreferenceSync=passed`, `tekitStatusReader=passed`, `tekitVpnPointer=passed`, `tekitConnectCompanion=passed` and `tekitDockForwarding=passed`. The default scenario also requires `tekitProfileAvailabilitySmoke=passed`, `tekitPrimaryPointer=passed`, `tekitSaveDuringSync=passed` and `tekitHomeGesture=passed`.

After the default scenario disconnects, the test saves the revoked URI in Companion's pending release record. This simulates interruption after Android released the URI and before Companion cleared the record. The test verifies that the incoming URI, Android permission and live connection are absent and reports `tekitCompanionReleasePending=passed`. The runner stops Companion and starts the [Settings handoff test](../../app/src/androidTest/kotlin/app/tekit/sharing/SetupConnectionInstrumentedTest.kt) in the Managed Profile. A local test Binder supplies the Daemon handshake and setup replies. It performs no package or policy changes.

The test taps 重新安装并连接域外 Companion on 网络, pauses and resumes Settings, then returns a successful setup reply. Primary must save the installation result without opening a connection. A fresh tap and successful reply must open exactly one connection activity. Companion must finish the interrupted release before accepting the new URI. The test checks the live session, persisted read-only URI and saved record.

The same Binder supplies a synthetic task and JPEG snapshot to Primary's Dock. The test waits for the task and close-all control to appear and checks the decoded thumbnail in `DockController`. It then signals Binder death while Dock is open. The task controls and thumbnails must disappear, the local grid must open Settings, and reopening Dock must show the offline grid. The test revokes the URI grant during cleanup. The runner requires both `tekitSetupConnection=passed` and `tekitDockSessionLoss=passed`.

The [Home button test](../../app/src/androidTest/kotlin/app/tekit/sharing/DockHomeInstrumentedTest.kt) opens Device settings and selects 长按主屏幕键. A local Daemon fixture records the Assistant policy and simulates two removal results without changing the installed package or Android's Assistant setting. An uncertain result leaves Home selected and the installation record intact. A confirmed result must clear both, disable the Home choice and withdraw the Assistant request. A separate instrumentation run starts Primary without Daemon and verifies that the saved mode is Off and setup is manual. The runner requires `tekitDockHomeRemoval=passed` and `tekitDockHomeRestart=passed`.

With the installation record cleared, a rejected setup request leaves Primary with a pending setup intent and no active grant. A new Primary process opens Settings and receives a successful automatic setup reply from the test Binder. The test checks that exactly one handoff opens without a tap, that Companion has read-only access and that Primary has a live session and a confirmed installation record. Disconnecting and connecting again from Primary must create a distinct session and preserve the installation record. Both Settings handoff tests check for an empty session immediately when Primary's revoke call returns. The runner requires `tekitFirstSetupPending=passed` and `tekitFirstSetupConnection=passed`.

<a id="android-9-双侧-vpn-策略与-tun-交接"></a>

## Android 9 VPN policy and TUN handoff

Add `--vpn-smoke` to the cross-profile run.

```powershell
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke --vpn-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

To check the installer preference through the same connection, run the command with `--host-install` as well.

```powershell
node tools/emulator/run.js --avd tekit28_aosp --managed-profile-smoke --host-install --vpn-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

After deployment the runner loads the [Debug bridge check](../../daemon/src/debug/kotlin/app/tekit/daemon/BridgeVersionSmokeMain.kt) from Primary's installed base APK on the Android 9 emulator. The UID 1000 process parses the target with `DaemonMain` and checks Android's Managed Profile list and the work profile pointer through [DaemonTarget](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonTarget.kt). It requires the Daemon instance lock to be free and holds it until process exit. Contention fails the check without requesting a handoff.

The test uses `ProviderClient` to open Primary's `BridgeProvider` in the deployed profile. It sends an inert Binder with the product version missing and then with an invalid version. Each reply must contain exactly the installed product version. Both requests stop at version negotiation, before session publication or service Binder exchange. The process rechecks the selected profile under the lock before serving the handshake.

The [matching-version check](../../daemon/src/debug/kotlin/app/tekit/daemon/PrimaryHandshakeSmoke.kt) uses the production [DaemonAppSessions](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonAppSessions.kt) to open both bridges. The first Primary binding releases waiting calls and starts the Main User loop. Before Companion installation, Primary must complete its handshake with no Companion attached. The production [DaemonServer](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) authenticates the Binder caller and dispatches asynchronous requests. The [Daemon queries](../../daemon/src/main/kotlin/app/tekit/daemon/CoreHandlers.kt) report the process identity, lifecycle and attached Primary. The fixture expects hello, status, policy, then permissions.

Primary requests `companion.setup` when its session becomes ready. The Debug fixture runs [CompanionSetupFlow](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupFlow.kt) under the exclusive gate. Android installs Primary's existing `app.tekit` APK for Main User. The fixture checks the installed identity and simulates a Main User policy application failure. The reply must confirm installation while keeping setup pending. The fixture waits for the reply worker to finish and checks that the gate has reopened. Stopping the bridge must withdraw the published `PrimaryBinding`.

The runner checks that Main User starts without tekit and finishes with the same base APK as Primary. The required markers are `TEKIT_BRIDGE_TARGET_OK`, `TEKIT_BRIDGE_VERSION_OK`, `TEKIT_BRIDGE_INSTALL_OK` and `TEKIT_BRIDGE_HANDSHAKE_OK`, in order, each with the deployed profile ID and product version. This test uses Android's existing-package installer. It leaves out the production APK streaming path, OEM catalogue and policy writes. The fixture rejects task snapshots and log streams.

The [shell observer](../../bootstrap/src/debug/kotlin/app/tekit/adb/PrimaryDaemonObservationSmokeMain.kt) reads the selected Primary's session before, during and after the first bridge check. It must receive `null` offline, observe the ready session through the [Bootstrap reader](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDaemonObservation.kt) and receive `null` again after Binder death. During the live session, a mismatched product version must return `null` between two successful reads. The runner checks `TEKIT_DAEMON_OBSERVATION_OFFLINE_OK`, `TEKIT_DAEMON_OBSERVATION_READY_OK` and `TEKIT_DAEMON_OBSERVATION_WITHDRAWN_OK` against the installed user and product version.

In a fresh Primary process, [SetupConnectionInstrumentedTest](../../app/src/androidTest/kotlin/app/tekit/sharing/SetupConnectionInstrumentedTest.kt) checks the saved record for `companionInstalled=true` and `companionSetupIntent=PENDING` before reporting `tekitHostCompanionPending=passed`. The Network page must offer to reinstall Companion. Both the connection and its persisted grant must be absent until the test taps Connect. The runner requires `tekitHostCompanionInstall=passed` for these checks.

The VPN scenario sets `installCompanion` to `true` and supplies `{"autoActivation":false}` as `appConfig`. Companion must read the saved value on its first connection, after the Managed Profile restarts and when a fresh grant connects the two users. The runner requires `tekitHostPreferences=passed` along with the VPN results.

The ownerless Companion fixture verifies Android's VPN consent dialog and uses the emulator's existing system UID test identity to configure live Main User Always-on VPN and Lockdown. The forwarding test runs with Daemon offline. The first cycle checks that the live snapshot, preference page, Provider and bridge Binder reflect the saved switch while Android's URI grant stays unchanged. In the second cycle, Primary starts while disconnected and Companion has an unknown VPN intent, a stopped service and no attached Main User TUN. After the new grant, Companion receives the on value and TUN acknowledgment. Switching the VPN off stops both services, clears Primary's owner-managed VPN policy and preserves the Main User policy for Android to manage.

While the VPN runs, the test removes the profile pointer. Activity Manager must show that Primary's VPN service stops while the Primary process keeps the same PID. Companion must stop forwarding and report an unknown switch value. Both users retain Always-on VPN and Lockdown. Restoring the pointer must bring back Primary's VPN service, forwarding and TUN acknowledgment.

The test also stops the Managed Profile and checks that the Primary bridge Binder dies and the live snapshot clears. After unlock, forwarding must resume and TUN acknowledgment must arrive before any diagnostic broadcast to Primary. The single persisted grant keeps its URI and persistence time across profile restart.

Before and after the profile restart, the owner check opens a loopback TCP connection from Companion to Primary. Primary looks up both ends locally and through the live Companion endpoint. Each side must recognize its own tekit socket and return no owner for the other user's socket. The loopback connection stays on the emulator.

The [traffic receiver](../../app/src/androidTest/java/app/tekit/sharing/VpnTrafficReceiver.java) runs under the separate `app.tekit.test` UID in each user. Android excludes the VPN provider's own package, `app.tekit`, from both tunnels. The receiver sends a UDP DNS query for a synthetic `.test` name to `172.19.0.2` through its VPN network and checks mihomo's fake-IP answer. The test requires the expected test UID in each user and distinct VPN interfaces before and after the profile restart.

The test keeps the original Companion connection across profile restart. Once its replacement is live, the original handle must reject preference reads, Dock requests and VPN policy checks. Closing that handle again must leave the replacement connected with the same preferences throughout the socket and traffic checks. Disconnecting from either side must invalidate the corresponding handle.

The runner requires `tekitLiveProfileRestart=passed`, `tekitVpnSmoke=passed`, `tekitVpnOwners=passed`, `tekitVpnTraffic=passed` and `tekitCompanionSessionLifetime=passed` in addition to the shared cross-profile markers.

### Companion process restart

Both VPN scenarios include a second instrumentation run in Main User. The first run connects Companion, starts both VPNs and records the process IDs, session nonce and persisted URI details in private test storage. After `tekitCompanionRestartPrepared=passed`, the runner stops the Main User app and checks that Primary has lost its Companion session while its own VPN stays up. The runner turns off the saved switch through Primary's Debug receiver and waits for the local VPN and policy to stop with Companion disconnected.

The second run requires a new Companion PID and the original Primary PID. Companion must sync the off value before the test opens any UI or queries the Provider. The persisted URI and its timestamp must match the checkpoint. Primary must reject the previous nonce. The test starts and stops both VPNs over the recovered connection, disconnects Companion and clears the checkpoint before reporting `tekitCompanionRestart=passed`.

On the host-install scenario, a separate phase starts the real Daemon after the offline checks. With a live Primary connection, the ordinary Main User Companion must obtain and clear Always-on VPN and Lockdown through its Daemon recovery path. Primary then removes Companion through the real Daemon handler. The runner requires `tekitDaemonVpnRecovery=passed`, `tekitRealCompanionRemoval=passed`, Main User package absence, Primary's original APK and pointer, and a clean Daemon exit. The fixture has no OEM MDM provider.

### Daemon sessions with both users installed

After the direct connection closes, the host installer scenario runs the Debug bridge check with `--both-users`. Primary must complete the handshake through the permission read. If Primary requests setup again, the fixture returns `UNAVAILABLE` and leaves the installation intact. The Companion attachment must observe the published Primary binding. Both Providers must report the same APK and app ID with distinct Android user IDs and UIDs.

[SessionAccess](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) must map those UIDs to their respective attachments. The fixture checks that Companion can query the lifecycle and that policy, permissions and setup are restricted to Primary. Stopping Companion's bridge must leave the original Primary binding available. After withdrawing both sessions the process reports `TEKIT_BRIDGE_USERS_OK` following the three Primary markers. The runner checks the deployed profile ID and product version on every marker.

<a id="单用户管理权限启动回执与-uri-授权"></a>

## Single-user App instrumentation

Install both App APKs on an AVD in the matrix. Main User runs tekit without registering it as an administrator. Cross-profile cases require a Managed Profile test argument and are skipped in this mode.

The [service lifecycle tests](../../app/src/androidTest/kotlin/app/tekit/ui/ManagementStatusInstrumentedTest.kt) simulate an accessibility setup exception and an unbind on an unattached service. Both paths must clear the failed instance and its receiver registration flag. The same instance must accept a fresh connection after setup fails. Late cleanup from that instance must preserve a replacement connection. The tests invoke the app's connection callbacks directly and leave Android accessibility settings untouched.

The [Primary handoff tests](../../app/src/androidTest/kotlin/app/tekit/sharing/PrimaryConnectionInstrumentedTest.kt) simulate two windows trying to launch the same prepared Intent and a window resuming at the deadline. Only one launch callback may run for a valid request. The test supplies the Android result locally and checks that Primary verifies the original token once. The expired request must finish without dispatching an Intent or reporting success.

The [Dock disconnect test](../../app/src/androidTest/kotlin/app/tekit/dock/DockDisconnectInstrumentedTest.kt) renders the production Dock screen in a private Debug activity. It supplies a task and a synthetic thumbnail, then changes the session to disconnected. The local grid must replace the task controls and late replies must leave the thumbnail cache empty. The separate Files entry test sends a valid Dock shortcut to an unmanaged installation and requires reinstall guidance without launching Dock.

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_aosp `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --runner app.tekit.test/androidx.test.runner.AndroidJUnitRunner
```

The [entry tests](../../app/src/androidTest/kotlin/app/tekit/ui/ManagementStatusInstrumentedTest.kt) check the ownerless Main User runtime and its entry points while the Primary connection is absent. Companion remains idle with no live preferences and offers Android VPN Settings. Managed Profile-only entries close in Main User.

The [startup Provider tests](../../app/src/androidTest/kotlin/app/tekit/primary/bootstrap/PrimaryStartupProviderInstrumentedTest.kt) check that ordinary callers cannot read startup receipts or Daemon readiness. An ADB shell query in Main User returns neither a receipt for the work profile nor a ready session. A [separate Provider test](../../app/src/androidTest/kotlin/app/tekit/ipc/BridgeProviderInstrumentedTest.kt) verifies that an ordinary app UID cannot register a Daemon Binder by claiming system identity in the request.

A separate test Activity runs under a different UID in the same Android user. The production status Provider denies that caller even with an Android URI read grant. The Debug Provider returns an empty cursor so the test can verify grant scope, persistence and revocation. The [Binder handoff tests](../../app/src/androidTest/kotlin/app/tekit/sharing/StatusSnapshotTest.kt) verify that Companion accepts the Primary bridge from an empty cursor and rejects missing or incorrect Binders and cursors containing data.

The [remote handshake test](../../app/src/androidTest/kotlin/app/tekit/ipc/DaemonRegistryInstrumentedTest.kt) connects the production Primary session and client to two [private Debug services](../../app/src/debug/kotlin/app/tekit/ipc/testfixture/RegistryBinderService.kt) in separate processes under the ordinary app UID. The first service accepts a fixed policy as a no-op and returns a test permission snapshot. The replacement reports a matching product version in `system.hello` and a mismatch in `system.status`. Its call history must end there. When the replacement dies, Primary must repeat the full handshake with the surviving service under a new generation. The original client stays invalid.

The restored session receives an enabled accessibility reading from the simulated repair. A refresh reads status and permissions again and returns the fixture's disabled value. The fixture then reports a disconnected Primary while its Binder stays alive. The next refresh must stop at status, invalidate the client and withdraw Dock task access. The App runner requires `tekitDaemonHandshake=passed` after the final disconnect.

Both private services use the [production generic dispatcher](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) with a synthetic Primary attachment and inert handlers. The runner requires `tekitDaemonDispatch=passed` after checking malformed parameters, unknown methods, missing descriptors and rejected single-file and multi-file calls. A pipe checks that the fixture releases every received writer. A subsequent policy call verifies that the exclusive gate is available.

The Companion setup test uses a temporary Primary record and the same Binder transport. The service returns two simulated failures for the first `companion.setup` request. Primary must keep `PENDING` and leave installation unconfirmed. A second handshake must send no setup request. An explicit retry confirms installation and returns a setup error. Primary must save `companionInstalled=true`, keep `PENDING`, display the error through the Settings action and skip the handoff.

The next explicit retry succeeds. The fixture blocks the first local write with an empty directory at the temporary file path. Primary must recover the write, publish and save `DONE` and preserve all other fields. The Settings action must then check the grant and request one handoff. The test supplies an inactive grant and records the launch request locally. It verifies that the write retry sends no additional RPC. The runner requires `tekitCompanionPartialSetup=passed` and `tekitCompanionSetupReply=passed`. The service performs no installation or device policy changes.
