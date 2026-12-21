# Bootstrap implementation

Bootstrap deploys Primary into the Managed Profile selected by the work profile pointer. A matching Settings receipt confirms that Primary is ready. Bootstrap verifies the pointer and installed package. The host checks the installed APK digest against its local file. [Host installer](../../boot/README.md) · [Release package](release.md)

## Preflight

Bootstrap runs with the authorized ADB shell identity. It checks that Main User is in the foreground, running, and unlocked with the keyguard dismissed. It checks these conditions before reading the staged APK metadata, again after hashing the APK and before opening Primary.

The [device entry point](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) uses the single `app.tekit` base APK on `CLASSPATH`. An optional APK argument must be nonblank and resolve to that same canonical path. Bootstrap accepts an optional `--app-config` path and a [session observation timeout](#deployment-and-daemon-assistance-results) in `--daemon-wait-ms`. Extra APK arguments, unknown or repeated options and invalid option values fail input validation.

[APK validation](../../bootstrap/src/main/kotlin/app/tekit/adb/ApkMetadata.kt) requires the full Android `longVersionCode` to equal `110` and `versionName` to equal `tekit`. Bootstrap checks this identity before changing the profile and again on the installed package. The [deployment receipt](protocol.md#bootstrap-回执) reports the product version and APK digest separately.

An exclusive device lock serializes Primary deployments. A partial WakeLock covers APK inspection, profile provisioning, grants and startup verification within a 180-second deadline. Bootstrap checks the deadline and `isHeld` at deployment checkpoints and again after it receives the matching receipt. If the WakeLock expires, is lost, or cannot be verified, Bootstrap fails the deployment and withholds `primary-ready`. [Deployment](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeployment.kt) · [Preflight checks](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapPreflight.kt)

<a id="资料指针"></a>

## Work profile pointer and installation

`BootstrapMain` supplies the APK and the OEM reinstall operation to [PrimaryDeployment](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeployment.kt). Deployment selects the installation path, applies the grants, opens Primary Settings with the optional installer configuration and waits for the matching startup receipt. It invokes the OEM operation only for a reinstall.

`Settings.Global.tekit_managed_profile_user` is the sole work profile pointer. Android owns the user and its management state. Bootstrap owns initial selection and records the user ID. It creates a profile only if the pointer is absent. A malformed value or an unusable target makes deployment fail. [Pointer format](protocol.md#工作资料指针)

- **First deployment.** Bootstrap checks Android's Managed Profile provisioning policy before requesting creation under Main User. Android can authorize creation on a device without a Device Owner. The initial system package exclusion list comes from Android's package inventory and the 14-entry work profile system package keep list. Bootstrap validates the returned profile, checks the WakeLock, and saves and reads back the pointer before installing Primary. After installation, Bootstrap registers `app.tekit/app.tekit.primary.PrimaryAdminReceiver` as Profile Owner in the new Managed Profile. It verifies the owner and active admin, then starts the profile in the background and waits up to 20 seconds for it to be initialized, running, and unlocked with quiet mode off. [Profile selection and registration](../../bootstrap/src/main/kotlin/app/tekit/adb/ProvisionedProfile.kt) · [Android platform calls](../../bootstrap/src/main/kotlin/app/tekit/adb/AndroidProfilePlatform.kt) · [System package keep list](../primitives/07-hidden-api.md#79-工作资料软件包保留策略)
- **APK selection for a new profile.** Before creating a profile, Bootstrap checks for existing `app.tekit` code across users. The existing package must have a single base APK with the same SHA-256 as the input. A mismatch or a package query failure stops deployment before profile creation and pointer publication. Bootstrap repeats the check at installation to detect concurrent package changes. If the APK matches, Bootstrap calls `IPackageManager.installExistingPackageAsUser` for the Managed Profile and verifies the installed code. When Android has no existing package, Bootstrap submits a full installation session for that profile. [Shared APK check](emulator.md#android-9-existing-apk) · [Package installer](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellInstaller.kt)
- **Interrupted first start.** If Android has yet to initialize the selected profile, Bootstrap checks that it is an enabled Managed Profile of Main User with quiet mode off, the expected tekit Profile Owner and active admin. It verifies the installed Primary APK against the staged APK and starts the profile. The pointer, owner, admin and profile availability must pass readback before grants. This path uses the existing installation and owner registration.
- **Reinstall.** Bootstrap uses the saved user ID. The target must be an enabled, initialized Managed Profile of Main User, running and unlocked with quiet mode off, with the expected tekit Profile Owner and active admin. Bootstrap uses a replacement installation session for that user.

Bootstrap owns each full install session from the moment Android returns its ID. If opening the session or wrapping its Binder fails, Bootstrap closes any raw handle it acquired, calls `abandonSession` with that ID and reports the original failure. After opening the session, Bootstrap hashes the bytes copied into `base.apk`. It abandons the session on a write error, a length mismatch or a SHA-256 mismatch with the staged APK checked at preflight.

Bootstrap reads the package from the target user. It requires an enabled package with the expected Android metadata and a single base APK whose SHA-256 matches the staged file. This check precedes Profile Owner registration, permission grants and delivery of installer configuration. Once Settings reports readiness, Bootstrap repeats the package and digest checks and requires the same APK path before reporting success. [Deployment](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeployment.kt) · [Installed APK checks](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeploymentReceipt.kt)

Bootstrap reports an installation session timeout, rejection, or pending user confirmation as a deployment failure. Once saved, the pointer persists through later deployment failures. If Profile Owner registration fails, a retry stops at the ownership check. If the WakeLock check fails immediately after profile creation, Bootstrap reports the new user ID and stops before saving the pointer or installing Primary. Managed Profile deletion clears the matching pointer after Android confirms that the profile is gone. [Managed Profile deletion](removal.md)

<a id="部署授权"></a>

## Deployment grants

Bootstrap configures grants after verifying the target package and Profile Owner. It reads the package service's granted flags and checks each AppOp mode it sets. If a required write fails or readback disagrees, Bootstrap ends deployment before opening Settings.

| Android 9 grant | Scope and behavior |
| --- | --- |
| `READ_EXTERNAL_STORAGE` and `WRITE_EXTERNAL_STORAGE` | Runtime permissions for Primary in the selected Managed Profile. [Package service implementation](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellPermissions.kt) |
| `WRITE_SECURE_SETTINGS` | Android 9 stores this development grant at package scope. It also affects installations of the same package in other users. [AOSP permission service](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/permission/PermissionManagerService.java#L1343-L1354) |
| `android:write_settings` and `android:activate_vpn` | The operations are scoped to the installed Primary UID and package. Always-on VPN and Lockdown use each user's VPN policy. [AppOps implementation](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellAppOps.kt) · [VPN runtime](vpn-runtime.md) |
| `android:request_install_packages` | On Android 9, Bootstrap checks `DISALLOW_INSTALL_UNKNOWN_SOURCES` and `DISALLOW_INSTALL_APPS` in the target profile. If either restriction applies, Bootstrap reports that policy blocks external app installation, leaves the current AppOp mode in place, and continues Primary startup. Otherwise, Bootstrap sets the AppOp and verifies its mode. [Managed Profile installation](installation.md#域内安装与卸载) |

Install source authorization lets Primary request installation. Android decides whether its install session requires user confirmation. `INSTALL_PACKAGES` is a signature or privileged permission outside the shell runtime grant contract. [Android 9 platform manifest](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/res/AndroidManifest.xml#L2660-L2661)

<a id="primary-就绪"></a>

## Primary readiness

Bootstrap launches `SettingsActivity` in the selected profile with a request tied to that user ID and Bootstrap's compiled product version. Primary checks the product version at launch and when serving a receipt. This distinguishes releases that share the fixed Android package metadata. The external Activity entry requires `android.permission.DUMP`. The explicit Intent uses `NEW_TASK`, `CLEAR_TOP` and `SINGLE_TOP`. [Android 9 Activity Manager call](../primitives/09-system-context.md#android-9-的-adb-shell-调用)

Bootstrap shares a 30-second deadline between launch and receipt. It waits for the matching receipt when Android starts the Activity, brings its task forward, delivers the Intent to the top instance or queues the launch during a temporary app switch restriction. Other results fail deployment with the component, target user and Activity Manager result. [Startup implementation](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryStartup.kt) · [Receipt contract](protocol.md#bootstrap-回执)

Bootstrap treats `--app-config` as an optional raw file of at most 64 KiB. A missing, unreadable, or oversized file fails input validation before profile work. Bootstrap sends its bytes as unwrapped standard Base64 in the `app.tekit.installer.APP_CONFIG` extra. Primary owns decoding and persistence. [Installer configuration](state.md#installer-configuration)

The host maps the top-level boolean `installCompanion` to a separate launch option. Bootstrap sends `app.tekit.installer.INSTALL_COMPANION` as `false` when `--no-companion` is present and `true` otherwise. Both choices use the same Primary deployment and Daemon assistance sequence. Primary decides whether to request Companion setup.

Primary prepares each Bootstrap request even when Settings is already open. It considers the payload only while `installerConfigPending` is `true` in the product record. For a pending record, Settings clears the field and saves the validated configuration in one write, then publishes the record before acknowledging startup. It saves the current configuration when the extra is absent, empty, or rejected. If loading or saving fails, Settings displays the error and reports `preparationFailed` with the current request token. Bootstrap stops as soon as it reads the matching failure. The host sees the affected Android user ID and a product record preparation error. The startup timeout covers requests without a matching result by the deadline. If preparation stops before the save commits, a later Bootstrap request can retry even after Primary restarts. [Installer configuration](state.md#installer-configuration) · [Settings Activity](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt)

Settings claims the [startup request](../../app/src/main/kotlin/app/tekit/primary/bootstrap/PrimaryStartupReceipt.kt) before preparing the product record. This immediately withdraws the preceding result. Only the window that owns the current request can publish or withdraw its result. Settings publishes a readiness receipt in memory once the record is ready, the Activity is resumed with window focus, the profile is unlocked and the pointer and Primary management checks pass.

Management access loss or window destruction withdraws the result. A recreated window can reclaim the current request with its original deadline. The window must pass the foreground checks again before republishing readiness. A preparation failure is final for that token in the running process. Bootstrap uses a fresh token for a retry. Both outcomes retain the first publication's expiration. The [receipt provider](../../app/src/main/kotlin/app/tekit/primary/bootstrap/PrimaryStartupProvider.kt) checks for the ADB shell UID, then rechecks the pointer and authority under Primary's own identity. A mismatch or timeout fails deployment.

## Management entry points

Primary's Settings, installation, and Dock entry points require the current user to match the pointer, the tekit Profile Owner and admin component to be active in that Managed Profile, and the component to have access to the profile's Always-on VPN policy. Companion's Assistant and VPN entry points independently check Main User's Device Owner or Profile Owner, active admin, and local VPN policy access. If access fails, the corresponding read-only status page gives the reinstall or Main User management guidance. [Management authority](../../app/src/main/kotlin/app/tekit/ManagementAuthority.kt) · [UX entry points](ui.md#界面入口与角色)

## Deployment and Daemon assistance results

After Settings confirms startup, Bootstrap verifies the enabled package, version code and base APK path under the deployment lock and WakeLock. The installed APK must have no splits and the same SHA-256 as the staged APK. Bootstrap reads back the required permissions and AppOps, checks that Main User is in the foreground and unlocked with the keyguard dismissed, and verifies that the pointer selects the deployed profile. The profile must be initialized, running and unlocked with quiet mode off, with tekit as Profile Owner and its admin active.

Bootstrap reads the package again after these checks. A replacement at a different path or a change to the split APK list invalidates the receipt. Bootstrap withholds `primary-ready` and skips Daemon assistance on failure. The host verifies the digest against its local APK before reporting deployment success.

The host runs Bootstrap from the APK it stages for deployment. Bootstrap checks the fixed Android version code `110` and name `tekit` before profile creation and again on the installed package. The [deployment receipt](protocol.md#bootstrap-回执) includes both fields and the independent `productVersion` from that APK's Bootstrap build configuration. Direct callers use the same APK for `CLASSPATH` and the APK argument if supplied. [Deployment receipt implementation](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeploymentReceipt.kt)

The device entry point exits `1` for deployment failure and `0` for success. The host reports the failing phase, available device output, and a filtered `logcat` tail. Each [host installer](../../boot/installer/pipeline.js) invocation stages the APK and optional configuration under unique paths and attempts to remove those files even after an interrupted push. A direct caller of `BootstrapMain` retains ownership of its input files. [Installer diagnostics](../../boot/README.md#installer-diagnostics)

After `primary-ready`, Bootstrap attempts Daemon startup and reports a separate `daemon-assist` outcome. It asks Primary whether its current Daemon session is ready. Only the selected profile can confirm a matching session. This observation describes the connection at the time of the check. A failed attempt or an unverified session produces a warning and leaves the verified deployment intact.

The host passes `timeouts.daemonSec` to Bootstrap as `--daemon-wait-ms`. Direct callers can supply a positive integer from 1 through 2147483647 milliseconds. The default is 120000 milliseconds. The observation deadline includes waiting for the Provider. The host's `bootstrapSec` bounds the entire helper invocation. [Result format](protocol.md#daemon-session-observation) · [Daemon sessions](daemon.md)
