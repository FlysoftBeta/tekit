<a id="protocol-实现"></a>

# Protocol implementation

The `protocol` module defines the identifiers, request and reply shapes, and error codes shared by Primary in the Managed Profile, Companion in Main User, Daemon and Bootstrap. The Bridge defines Binder transport and descriptor ownership. The Boot network has a separate HTTP contract. [Bridge](bridge.md) · [Boot network](rewriter-runtime.md#主机侧-boot-网络)

## Endpoints

`Endpoints` is the source of shared identifiers. Main User is Android user 0. Daemon's target user is the selected Managed Profile.

<a id="身份与进程"></a>

### Identity and processes

| Constant | Value |
| --- | --- |
| `APP_PACKAGE` | `app.tekit` |
| `USER_ID` | `0` (Main User) |
| `USER_ID_RANGE` | `100000` |
| `MAX_USER_ID` | `99999` |
| `SYSTEM_UID` | `1000` |
| `SHELL_UID` | `2000` |
| `INSTANCE_LOCK_NAME` | `app.tekit.daemon` |
| `DAEMON_NICE_NAME` | `tekit-daemon` |
| `BOOTSTRAP_NICE_NAME` | `tekit-adb` |
| `SELF_APP_ID` | `1922656` |
| `SELF_DOWNLOAD_PREFIX` | `https://api.changyan.com/tekit/apk/` |

<a id="bootstrap-标识"></a>

### Bootstrap identifiers

| Constant | Value |
| --- | --- |
| `EXTRA_INSTALLER_APP_CONFIG` | `app.tekit.installer.APP_CONFIG` |
| `EXTRA_PRIMARY_STARTUP_REQUEST` | `app.tekit.installer.PRIMARY_STARTUP_REQUEST` |
| `PRIMARY_STARTUP_AUTHORITY` | `app.tekit.primary-startup` |
| `PRIMARY_STARTUP_METHOD` | `receipt` |
| `PRIMARY_STARTUP_RECEIPT` | `receipt` |
| `PRIMARY_STARTUP_PREPARATION_FAILED` | `preparationFailed` |
| `PRIMARY_STARTUP_TIMEOUT_MS` | `30000` |
| `PRIMARY_DAEMON_SESSION_METHOD` | `daemonSession` |
| `PRIMARY_DAEMON_READY_USER` | `readyUserId` |

<a id="bridge-标识"></a>

### Bridge identifiers

`BRIDGE_AUTHORITY` is `app.tekit.bridge` and `BRIDGE_METHOD_ATTACH` is `attach`. The Provider verifies the caller and the running APK before comparing product versions. The reply to a request with a missing or mismatched Daemon product version contains only the App's `productVersion`. The full reply describes the App process, its installed APK and the Android services available to the session. [Attach request and reply](bridge.md#attach-request-and-reply)

| Constant | Bundle key | Type or meaning |
| --- | --- | --- |
| `BRIDGE_EXTRA_DAEMON` | `daemon` | `IDaemonService` Binder |
| `BRIDGE_EXTRA_PRODUCT_VERSION` | `productVersion` | Daemon's compiled product version (String) |
| `BRIDGE_EXTRA_PID` | `pid` | Caller PID (Int) |
| `BRIDGE_EXTRA_UID` | `uid` | Caller UID (Int) |
| `BRIDGE_REPLY_PACKAGE_MANAGER` | `packageManager` | `IPackageManager` Binder |
| `BRIDGE_REPLY_PACKAGE_INSTALLER` | `packageInstaller` | `IPackageInstaller` Binder |
| `BRIDGE_REPLY_WINDOW_MANAGER` | `windowManager` | `window` service Binder |
| `BRIDGE_REPLY_ACTIVITY_TASK_MANAGER` | `activityTaskManager` | `activity_task` service Binder, optional on Android 9 |
| `BRIDGE_REPLY_USAGE_STATS_MANAGER` | `usageStatsManager` | `usagestats` service Binder |
| `BRIDGE_REPLY_APP_UID` | `appUid` | App UID (Int) |
| `BRIDGE_REPLY_APP_USER_ID` | `userId` | Android user ID (Int) |
| `BRIDGE_REPLY_PACKAGE` | `packageName` | App package name (String) |
| `BRIDGE_REPLY_SOURCE_DIR` | `sourceDir` | Installed APK path (String) |
| `BRIDGE_REPLY_PROCESS_SOURCE_DIR` | `processSourceDir` | Running APK path captured at Provider creation (String) |
| `BRIDGE_REPLY_PRODUCT_VERSION` | `productVersion` | App's compiled product version (String) |
| `BRIDGE_REPLY_VERSION_CODE` | `versionCode` | Android package version code (Int) |
| `BRIDGE_REPLY_VERSION_NAME` | `versionName` | Installed Android package version name (String) |
| `BRIDGE_REPLY_SIGNATURE` | `signature` | Signing certificate MD5 (String) |
| `BRIDGE_REPLY_MD5` | `md5` | Installed APK MD5 (String) |
| `BRIDGE_REPLY_SIZE` | `size` | Installed APK size in bytes (Long) |

<a id="设备与-oem-标识"></a>

### Device and OEM identifiers

| Constant | Value |
| --- | --- |
| `ENGINEER_MODE_PACKAGE` | `com.sprd.engineermode` |
| `ENGINEER_MODE_ACTIVITY` | `com.sprd.engineermode.EngineerModeActivity` |
| `ACCESSIBILITY_COMPONENT` | `app.tekit/app.tekit.EngineerModeActivationService` |
| `MDM_SERVICE_PACKAGE` | `com.iflytek.mdmservice` |
| `MDM_SERVICE_APP_INFO_AUTHORITY` | `com.iflytek.mdmservice.provider.AppInfoProvider` |
| `MDM_SERVICE_HELPER_AUTHORITY` | `com.iflytek.mdmservice.provider.PolicyHelperProvider` |
| `MDM_STORE_PACKAGE` | `com.iflytek.mdmstore` |
| `MDM_ADMIN_PACKAGE` | `com.iflytek.mdmadmin` |
| `IFly_LOGIN_AUTHORITY` | `com.iflytek.iflylogin.userdata` |
| `PACKAGE_INSTALLER_PACKAGE` | `com.android.packageinstaller` |
| `INSTALL_WHITELIST_KEY` | `install_whitelist` |
| `MANAGED_PROFILE_USER_KEY` | `tekit_managed_profile_user` |
| `AUTO_ACTIVATION_SUPPRESSION_KEY` | `tekit_auto_activation_suppressed_boot` |

<a id="工作资料指针"></a>

### Work profile pointer

Bootstrap records the selected Managed Profile's user ID in `Settings.Global.tekit_managed_profile_user`. The value is an ASCII decimal string in `1..99999`. The first digit must be `1..9`. Signs and whitespace are invalid. Android callers use `Endpoints.parseManagedProfileUserId`. The deployment receipt uses the same ID format. [Host deployment verification](../../boot/README.md)

| Reader | Behavior when the pointer is unavailable or invalid |
| --- | --- |
| [Bootstrap](bootstrap-helper.md#work-profile-pointer-and-installation) | An absent pointer allows profile creation. A malformed value or an unusable target stops deployment. |
| [Primary](app.md#runtime-selection-and-authority) | `ManagedProfilePointer` returns null for a missing, unreadable or malformed pointer. Startup requires a valid selection of the current user to assemble Primary and publish a startup receipt. An open Primary window shows the reinstall page if the pointer becomes unavailable or selects another user. |
| [Daemon startup](daemon.md#process-startup-and-target-validation) | A missing, unreadable or malformed pointer stops startup before the instance lock. The target must match the pointer and be a Managed Profile of Main User. |
| [Companion connection](bridge.md#profile-status-sharing) | The live connection ends, saved preferences become unavailable and VPN forwarding stops. Companion retains the grant and can release it while the source is unavailable. |
| [Managed Profile deletion](removal.md) | A malformed value blocks deletion. With an absent pointer Daemon can only confirm that the target profile is already absent. |

<a id="boot-网络标识"></a>

### Boot network identifiers

`NETWORK_HOST` is `api.changyan.com` and `NETWORK_PRIVATE_PORT` is `44752`. The status contract uses `NETWORK_STATUS_NETWORK = "tekit"`, `NETWORK_STATUS_ROLE = "boot"` and `NETWORK_STATUS_VERSION = 1`. `Endpoints` defines the status and passthrough URLs. `BootPassthroughRequest` and `BootPassthroughResponse` define the relay payloads. [Boot network](rewriter-runtime.md#主机侧-boot-网络)

<a id="bootstrap-回执"></a>

## Bootstrap receipt

Bootstrap creates a fresh [PrimaryStartupRequest](../../protocol/src/main/kotlin/app/tekit/protocol/PrimaryStartupRequest.kt) for each Settings launch. `EXTRA_PRIMARY_STARTUP_REQUEST` carries `<UUID v4>:<userId>:<productVersion>`. The UUID is canonical lowercase and the user ID follows the work profile pointer format. The product version has three decimal components separated by dots. Each component is zero or a positive integer without leading zeros. Settings and the receipt Provider require an exact match with the current Android user and `BuildConfig.PRODUCT_VERSION`. [Primary readiness](bootstrap-helper.md#primary-readiness) · [Installer configuration](state.md#installer-configuration)

In the selected profile, Bootstrap calls `receipt` on `app.tekit.primary-startup` with the original request string as the argument. The [Provider](../../app/src/main/kotlin/app/tekit/primary/bootstrap/PrimaryStartupProvider.kt) is available after user unlock, requires `android.permission.DUMP` and checks that the Binder caller is `SHELL_UID`. It returns `null` while preparation is pending, when Primary lacks management authority or when no current result matches the request.

| Bundle key | Value | Bootstrap action |
| --- | --- | --- |
| `receipt` | Original request string | Verify the installed package, grants and selected profile before reporting readiness. |
| `preparationFailed` | Original request string | Stop deployment and identify the affected user. Settings displays the local error. |

Each response has exactly one field. Bootstrap rejects an unexpected key, extra fields or a mismatched token. Launch and polling share a 30-second deadline. A published result expires 30 seconds after its first publication. A fresh request supersedes it immediately.

After verifying the selected profile and installed package, Bootstrap writes one deployment receipt to standard output.

```text
tekit-adb: primary-ready user=<userId> versionCode=110 sha256=<digest> versionName=tekit productVersion=<productVersion>
```

The user ID follows the startup request rules. The digest is the installed base APK's SHA-256 as 64 lowercase hexadecimal characters. The Android package identity requires `versionCode=110` and `versionName=tekit`. The independent `productVersion` comes from Bootstrap's `BuildConfig.PRODUCT_VERSION`. It has three dot-separated decimal components, each written as `0` or as a positive integer without leading zeros. The [host parser](../../boot/installer/primary-receipt.js) and Android test runner read the same format. The host requires exactly one receipt and a digest matching its local APK.

### Daemon session observation

Bootstrap calls `daemonSession` on the same shell-only Provider in the selected profile. The argument is the Bootstrap APK's `productVersion`. A positive reply contains a single `Int` field, `readyUserId`, equal to the profile user ID. Primary checks its role, management authority, product version and current ready Binder attachment. A missing session or a failed check returns `null`. This read leaves the Settings receipt and session lifecycle unchanged.

The helper reports one assistance outcome after the deployment receipt.

| Output line | Meaning |
| --- | --- |
| `tekit-adb: daemon-assist session-ready user=<userId>` | Primary observed a ready session in the deployed profile. The session may have existed before this installation. |
| `tekit-adb: daemon-assist unverified` | The attempt finished without a valid session observation. |
| `tekit-adb: daemon-assist failed` | The optional startup attempt failed. |

The host accepts a positive result only for the profile in the verified deployment receipt. A missing, ambiguous, malformed or late result leaves the session unverified. [Deployment and Daemon assistance results](bootstrap-helper.md#deployment-and-daemon-assistance-results)

<a id="帧与错误"></a>

## Frames and errors

`WireJson` uses `classDiscriminator = "type"`, `encodeDefaults = true`, `explicitNulls = true`, `ignoreUnknownKeys = false` and `isLenient = false`.

~~~json
{"type":"response","id":0,"result":null}
{"type":"failure","id":0,"error":{"code":"bad_request","message":"..."}}
~~~

`Frame.Response` has `id` and `result`. `Frame.Failure` has `id` and `error`. Daemon sends ID `0` and the decoder accepts any `Long`. Unknown fields, unknown enum values and missing required fields fail decoding. Fields with declared defaults may be omitted.

Malformed frames, unknown frame types and malformed method results surface as `PROTOCOL`. Malformed parameters return `BAD_REQUEST`. `Handlers` preserves the code and message of an `RpcException` and propagates `CancellationException`. For other handler failures Daemon records `lastError` through `onUnexpected`, and `Handlers` returns `INTERNAL` with the method name and exception description. `Throwable.describe()` visits up to four entries in the cause chain and uses the message without the class name for `RpcException`.

`RpcError` contains `code` and `message`. App recovery retains an install claim when `mayHaveExecuted` is true and restores the previous claim state when it is false. `transient` marks errors for which the peer may serve a later call. [Install claim recovery](installation.md#main-user-file-registration-and-installation)

| Enum | Wire value | `mayHaveExecuted` | `transient` |
| --- | --- | --- | --- |
| `UNAVAILABLE` | `unavailable` | false | true |
| `BAD_REQUEST` | `bad_request` | false | false |
| `UNKNOWN_METHOD` | `unknown_method` | false | false |
| `NOT_FOUND` | `not_found` | false | false |
| `PERMISSION_DENIED` | `permission_denied` | false | false |
| `PROTOCOL` | `protocol` | false | false |
| `TIMEOUT` | `timeout` | true | true |
| `DISCONNECTED` | `disconnected` | true | true |
| `IO_ERROR` | `io_error` | true | false |
| `INTERNAL` | `internal` | true | false |

<a id="通用方法"></a>

## Generic methods

`Methods` defines each wire name and its parameter and result serializers. All three generic transports send the same JSON parameter format and return one callback frame. `callWithFile` carries one descriptor and `callWithFiles` carries the base APK before the splits. Daemon closes its received file descriptors before replying. The App closes the copies it passed to its client when the call ends. [RPC and descriptor ownership](bridge.md#rpc-and-descriptor-ownership)

The catalogue is the OEM `APP_INFO` Provider. `MainScope` provides the fixed Main User service scope. Methods listed in `MutatingMethods` wait up to five seconds to acquire exclusivity and return `UNAVAILABLE` on timeout or when Daemon is starting or stopping. Once the gate opens, the same caller UID must still identify the original attachment and role. Detach, replacement and ambiguous identity return `PERMISSION_DENIED` before the handler runs. Other methods dispatch without the exclusive gate. [Daemon lifecycle and dispatch](daemon.md#lifecycle-and-dispatch)

| Method | Parameters | Result | Transport | Scope | Exclusive | Session |
| --- | --- | --- | --- | --- | --- | --- |
| `system.hello` | `Unit` | `HelloResult` | `call` | Daemon | No | Both |
| `system.status` | `Unit` | `DaemonStatus` | `call` | Daemon | No | Both |
| `mainVpn.setPolicy` | `VpnPolicyParams` | `Unit` | `call` | Main User VPN | Yes | Companion |
| `profileVpn.setPolicy` | `VpnPolicyParams` | `Unit` | `call` | Managed Profile VPN | Yes | Primary |
| `system.permissions` | `Unit` | `PermissionSnapshot` | `call` | Main User | No | Primary |
| `system.policy` | `DevicePolicy` | `Unit` | `call` | Main User | Yes | Primary |
| `system.repair` | `Unit` | `PermissionSnapshot` | `call` | Main User | Yes | Primary |
| `system.startActivity` | `StartActivityParams` | `Unit` | `call` | Managed Profile | Yes | Primary |
| `system.reboot` | `Unit` | `Unit` | `call` | Device | Yes | Primary |
| `system.stop` | `Unit` | `Unit` | `call` | Main User settings and Daemon | Yes | Primary |
| `system.restart` | `Unit` | `Unit` | `call` | Daemon | Yes | Primary |
| `display.baseline` | `DisplayBaselineParams` | `DisplayBaseline` | `call` | Main User | No | Primary |
| `display.try` | `DisplayDensityParams` | `DisplayTrial` | `call` | Main User | Yes | Primary |
| `display.confirm` | `Unit` | `Unit` | `call` | Main User | Yes | Primary |
| `display.cancel` | `Unit` | `Unit` | `call` | Main User | Yes | Primary |
| `ifly.login` | `Unit` | `IflyLoginState` | `call` | OEM login Provider | No | Primary |
| `packages.versions` | `PackageVersionsParams` | `PackageVersions` | `call` | Main User package service | No | Primary |
| `mdm.apps` | `Unit` | `MdmApps` | `call` | Catalogue and Main User package services | No | Primary |
| `mdm.rowWrite` | `MdmRow` | `Unit` | `call` | Catalogue | Yes | Primary |
| `mdm.rowDelete` | `PackageParams` | `Unit` | `call` | Catalogue | Yes | Primary |
| `mdm.install` | `MdmInstallParams` | `MdmInstalled` | `callWithFiles` | Main User package services | Yes | Primary |
| `mdm.uninstall` | `PackageParams` | `Unit` | `call` | Main User package services | Yes | Primary |
| `profile.install` | `ProfileInstallParams` | `ProfileInstalled` | `callWithFiles` | Managed Profile package services | Yes | Primary |
| `mdm.appListPlan` | `Unit` | `AppListPlan` | `callWithFile` | Catalogue | No | Primary |
| `mdm.appListApply` | `AppListApply` | `AppListSyncResult` | `callWithFile` | Catalogue | Yes | Primary |
| `update.install` | `UpdateInstallParams` | `UpdateInstallReceipt` | `callWithFile` | Managed Profile package services | Yes | Primary |
| `companion.installed` | `Unit` | `Boolean` | `call` | Main User package service | No | Primary |
| `companion.setup` | `Unit` | `CompanionSetupResult` | `call` | Main User | Yes | Primary |
| `companion.remove` | `Unit` | `CompanionRemoveResult` | `call` | Main User | Yes | Primary |
| `managedProfile.delete` | `Unit` | `ManagedProfileDeleteResult` | `call` | Managed Profile and Main User settings | Yes | Primary |
| `tasks.recent` | `Unit` | `RecentTasks` | `call` | Managed Profile | No | Primary |
| `tasks.start` | `TaskParams` | `Unit` | `call` | Managed Profile | No | Primary |
| `tasks.remove` | `TaskParams` | `Unit` | `call` | Managed Profile | No | Primary |
| `usage.foreground` | `ForegroundSwitchesParams` | `ForegroundSwitches` | `call` | Managed Profile | No | Primary |

<a id="安装恢复和窗口操作"></a>

### Operation ownership

- `packages.versions` accepts 1 to 128 distinct, nonblank names in `packageNames`, excluding `app.tekit`. The `versions` map contains each requested name. Its value is either an `InstalledPackageVersion` with a 64-bit `versionCode` and `versionName`, or `null` when Android confirms absence. A failed read leaves the result unknown.
- `mdm.apps` reports `MdmApp.installedVersionCode` as a nullable 64-bit integer. `mdm.install` reports `MdmInstalled.versionCode` as a 64-bit integer. Both carry Android's full installed version. Catalogue and request targets use 32-bit integers. [Catalogue readback](mdm.md#catalogue-readback-and-app-lists)
- `profile.install` accepts a positive 64-bit `versionCode` and the same base-first descriptor set as `mdm.install`. Daemon ensures the device install allowlist entry and opens the Managed Profile installer session under one exclusive call. Primary verifies the package, full version and selected splits in its own package service after the reply. [Managed Profile installation](installation.md#域内安装与卸载)
- `update.install` replaces `app.tekit` in Daemon's fixed Managed Profile using exactly one APK descriptor. The request carries Android metadata `versionCode = 110` and `versionName = "tekit"` and must match the installed Primary's signer. Daemon verifies the installed APK's signer, Android version, size and digest before scheduling a restart from its installed path. Success returns the installed version code and digest. Primary owns the update phases. [Update order and recovery](installation.md#installation-order-and-recovery)
- `companion.installed` reads the installed bit of `app.tekit` in Main User, including hidden installations. An unavailable package service or a replaced Primary binding yields an error.
- Daemon owns `companion.setup` through installation, configuration and verification of the Main User Companion session. Empty `failures` means setup completed and requires `installationConfirmed=true`. With failures, `true` confirms only the installed package and `false` leaves its presence unconfirmed. Primary preserves the saved installation record on an unconfirmed result. [Companion setup and recovery](daemon.md#companion-setup-and-recovery)
- `companion.remove` and `managedProfile.delete` return separate result types. Empty `failures` confirms target absence and completion of that operation's cleanup. Android can stop Primary during profile deletion before the reply arrives. [Companion removal and Managed Profile deletion](removal.md)
- `mainVpn.setPolicy` and `profileVpn.setPolicy` take `VpnPolicyParams(enabled)` with a Boolean. The caller role selects the fixed Android user. Daemon updates tekit's Always-on VPN and Lockdown through the live Android VPN service and verifies the result. [Permission and policy recovery](permissions.md)
- Primary supplies a component to `system.startActivity`, which targets the Managed Profile. [Display, tasks and device operations](daemon.md#display-tasks-and-device-operations)

<a id="数据结构"></a>

### Data models

| Type | Fields and values |
| --- | --- |
| `HelloResult` | `daemonVersion: String`, `pid: Int`, `uid: Int`, `state: DaemonState` |
| `DaemonStatus` | `pid: Int`, `uid: Int`, `state: DaemonState`, `daemonVersion: String`, `appUid: Int`, `appConnected: Boolean`, `cgroupDetached: Boolean`, `lastError: String?` |
| `DaemonState` | `STARTING`, `SERVING`, `EXCLUSIVE`, `STOPPING` |
| `DevicePolicy` | Boolean fields `usbDebugging`, `allowDocumentsUi` and `allowBluetooth`, `alwaysRunApps: List<String>`, and `dockAssistant: Boolean = false` |
| `PermissionSnapshot` | Required Boolean `accessibility` for tekit’s Main User accessibility service |
| `IflyLoginState` | String fields `userId`, `schoolId`, `classId` and `grantType`. The derived `loggedIn` is true for a nonempty `userId` other than `"0"`. |
| `ProfileInstallParams` | `packageName: String`, `versionCode: Long`, `files: List<InstallFile>`, `timeoutMs: Long` |
| `ProfileInstalled` | `packageName: String`, `versionCode: Long`, `versionName: String` |
| `UpdateInstallParams` | `packageName: String`, `versionCode: Int`, `versionName: String`, `signature: String`, `md5: String`, `size: Long`, `timeoutMs: Long` |
| `UpdateInstallReceipt` | `versionCode: Int`, `md5: String` from the verified installed APK |
| `CompanionSetupResult` | `failures: List<CompanionSetupFailure>`, `installationConfirmed: Boolean` |
| `CompanionRemoveResult` | `failures: List<CompanionRemoveFailure>` |
| `ManagedProfileDeleteResult` | `failures: List<ManagedProfileDeleteFailure>` |
| `CompanionSetupFailure`, `CompanionRemoveFailure`, `ManagedProfileDeleteFailure` | Each carries `error: RpcError` for its own operation. |

Primary owns the persistent `AppState`. RPC carries `DevicePolicy` and individual operation DTOs. Primary sets `DevicePolicy.dockAssistant` when Home mode is selected and Companion installation is confirmed. Daemon uses it to manage tekit's Main User Assistant assignment. Primary saves VPN intent in `AppState.vpnWanted`. Companion gets it with the automatic Activation preference through the cross-profile bridge. [Product state](state.md) · [Preference sync and VPN forwarding](bridge.md#preference-sync-and-vpn-forwarding)

`MdmRow` has `appId: Long`, `name`, `iconUrl: String? = null`, `packageName`, `downloadUrl`, `type: Int`, `size: Long`, `versionCode: Int`, `versionName`, `signature`, `md5` and `rating: Float`. Fields without an explicit type in this list are strings. [Catalogue and application list](mdm.md) · [Main User install result](installation.md#main-user-install-result)

`ForegroundSwitches(until, switches)` returns up to the newest 2,000 switches in chronological order. `RecentTask` has `taskId`, `packageName`, nullable `baseActivity`, `topActivity` and `label`, `lastActiveAt` and `running`. [Data model source](../../protocol/src/main/kotlin/app/tekit/protocol/Models.kt)

<a id="会话与版本"></a>

## Sessions and versions

Daemon waits up to 20 seconds for the first Primary session before authorizing generic calls. Companion attachment starts after Primary's session is published. Daemon matches the actual Binder caller UID to exactly one published session. A UID matching both or neither receives `PERMISSION_DENIED`. An authorized caller sending a blank method name receives `BAD_REQUEST`. An authorized method name with valid parameters and no registration for the chosen transport receives `UNKNOWN_METHOD`.

The method table specifies eligible roles. File calls require Primary. Typed Binder calls check their required role directly. `DaemonClient` reports `DISCONNECTED` for Binder death or replacement after dispatch and `TIMEOUT` when the reply deadline passes. The default generic RPC deadline is 30 seconds. [Bridge authorization and client behavior](bridge.md#rpc-and-descriptor-ownership)

| Version or asset | Source | Use |
| --- | --- | --- |
| Product version | `tekitProductVersion` in the [Gradle version catalog](../../gradle/libs.versions.toml) | The [App](../../app/build.gradle.kts) and [Daemon](../../daemon/build.gradle.kts) compile their own `BuildConfig.PRODUCT_VERSION`. `DaemonVersion` supplies Daemon's compiled product version for attachment, `system.hello` and `system.status`. |
| Android package version | Fixed `tekitAndroidCode = "110"` and `tekitAndroidName = "tekit"` in the [Gradle version catalog](../../gradle/libs.versions.toml) | Android package metadata in the full Bridge reply and the update request. |
| Rewriter certificate | `develop/release/cert/iflytek.pem`, embedded in `:vpn` as `BuildConfig.DEFAULT_REWRITER_PEM` | On-device Rewriter. [Release packaging](release.md#build-and-package) |

During Bridge attachment the App and Daemon each check the other's `productVersion` before publishing their binding. `system.hello` and `system.status` report `daemonVersion`, the compiled product version of the APK Daemon started from. In Primary's handshake, both replies must match `BuildConfig.PRODUCT_VERSION` before Primary sends policy and reads permissions. Primary also checks `daemonVersion` on subsequent status reads. [Primary handshake](app.md#daemon-attachment-and-companion-setup)

<a id="升级与代码入口"></a>

## Compatibility and code entry points

App, Daemon, Bootstrap and their AIDL interfaces ship in one APK. Wire fields, strict JSON decoding, frame shapes, error codes and flags, method names, Binder transactions, and Bridge keys are shared contracts. Attachment and handshake require a matching product version. Changes to the contract require corresponding updates on both ends. New methods use the serializers in `Methods` and the dispatcher for their transport. `MutatingMethods` governs exclusivity, `CompanionMethods` governs generic Companion access and the typed Binder methods enforce their own role checks. [Release preparation](release.md#prepare-a-release) · [Rewriter route contract](rewriter-runtime.md)

| Code | Responsibility |
| --- | --- |
| [Endpoints.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt), [DaemonLaunch.kt](../../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt) | Shared identifiers and Daemon launch arguments |
| [Methods.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Methods.kt), [Models.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Models.kt) | Method names, serializers and data models |
| [Frames.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt), [Errors.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Errors.kt), [Rpc.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Rpc.kt) | Frame encoding, errors and generic handlers |
| [DaemonServer.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt), [MutatingMethods.kt](../../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt), [CompanionMethods.kt](../../daemon/src/main/kotlin/app/tekit/daemon/CompanionMethods.kt), [SessionAccess.kt](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) | Dispatch, exclusivity and session authorization |
