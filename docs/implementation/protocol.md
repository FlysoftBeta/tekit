# protocol

Implementation contract for the wire protocol shared by the App, `tekit-daemon`, `tekit-adb` and the
profile helper. Code: [`Endpoints.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt),
[`Methods.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/Methods.kt),
[`Models.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/Models.kt),
[`Frames.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt),
[`Errors.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/Errors.kt),
[`Rpc.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/Rpc.kt),
[`DaemonLaunch.kt`](../../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt).

The bridge transport, descriptor ownership and AIDL transaction order are in
[bridge.md](bridge.md). Boot-network frames and host endpoints are in [mdm.md](mdm.md).

## Endpoints

`Endpoints` is the single constant table. Constants used by a transport are keyed by their wire name
in the sections that own that transport.

### Identity and versions

| Constant | Value |
| --- | --- |
| `PROTOCOL_VERSION` | `1` |
| `APP_PACKAGE` | `app.tekit` |
| `USER_ID` | `0` (main user) |
| `USER_ID_RANGE` | `100000` |
| `MAX_USER_ID` | `99999` |
| `SYSTEM_UID` | `1000` |
| `SHELL_UID` | `2000` |
| `INSTANCE_LOCK_NAME` | `app.tekit.daemon` |
| `DAEMON_NICE_NAME` | `tekit-daemon` |
| `BOOTSTRAP_NICE_NAME` | `tekit-adb` |
| `EXTRA_INSTALLER_APP_CONFIG` | `app.tekit.installer.APP_CONFIG` |
| `SELF_APP_ID` | `1922656` |
| `SELF_DOWNLOAD_PREFIX` | `https://api.changyan.com/tekit/apk/` |

### Bridge identifiers

| Constant | Value |
| --- | --- |
| `BRIDGE_AUTHORITY` | `app.tekit.bridge` |
| `BRIDGE_METHOD_ATTACH` | `attach` |
| `BRIDGE_METHOD_RESOLVE_OWNER` | `resolveOwner` |
| `BRIDGE_EXTRA_DAEMON` | `daemon` |
| `BRIDGE_EXTRA_PROTOCOL` | `protocolVersion` |
| `BRIDGE_EXTRA_PID` | `pid` |
| `BRIDGE_EXTRA_UID` | `uid` |
| `BRIDGE_REPLY_PACKAGE_MANAGER` | `packageManager` |
| `BRIDGE_REPLY_PACKAGE_INSTALLER` | `packageInstaller` |
| `BRIDGE_REPLY_WINDOW_MANAGER` | `windowManager` |
| `BRIDGE_REPLY_ACTIVITY_TASK_MANAGER` | `activityTaskManager` |
| `BRIDGE_REPLY_USAGE_STATS_MANAGER` | `usageStatsManager` |
| `BRIDGE_REPLY_NATIVE_LIBRARY_DIR` | `nativeLibraryDir` |
| `BRIDGE_REPLY_PRIMARY_ABI` | `primaryAbi` |
| `BRIDGE_REPLY_APP_UID` | `appUid` |
| `BRIDGE_REPLY_APP_USER_ID` | `userId` |
| `BRIDGE_REPLY_PACKAGE` | `packageName` |
| `BRIDGE_REPLY_SOURCE_DIR` | `sourceDir` |
| `BRIDGE_REPLY_PROCESS_SOURCE_DIR` | `processSourceDir` |
| `BRIDGE_REPLY_VERSION_CODE` | `versionCode` |
| `BRIDGE_REPLY_VERSION_NAME` | `versionName` |
| `BRIDGE_REPLY_SIGNATURE` | `signature` |
| `BRIDGE_REPLY_MD5` | `md5` |
| `BRIDGE_REPLY_SIZE` | `size` |
| `BRIDGE_REPLY_SESSION` | `session` |
| `BRIDGE_EXTRA_OWNER_PROTOCOL` | `protocol` |
| `BRIDGE_EXTRA_OWNER_SOURCE_IP` | `sourceIp` |
| `BRIDGE_EXTRA_OWNER_SOURCE_PORT` | `sourcePort` |
| `BRIDGE_EXTRA_OWNER_TARGET_IP` | `targetIp` |
| `BRIDGE_EXTRA_OWNER_TARGET_PORT` | `targetPort` |
| `BRIDGE_REPLY_OWNER` | `owner` |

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
| `AUTO_ACTIVATION_ENABLED_KEY` | `tekit_auto_activation_enabled` |

### Boot network identifiers

| Constant | Value |
| --- | --- |
| `PRIVATE_API_PATH` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b` |
| `NETWORK_HOST` | `api.changyan.com` |
| `NETWORK_PRIVATE_PORT` | `44752` |
| `NETWORK_STATUS_URL` | `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` |
| `NETWORK_PASSTHROUGH_PATH` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` |
| `NETWORK_PASSTHROUGH_URL` | `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` |
| `NETWORK_STATUS_NETWORK` | `tekit` |
| `NETWORK_STATUS_ROLE` | `boot` |
| `NETWORK_STATUS_VERSION` | `1` |

The two boot paths are mirrored in `boot/rewriter/private.js`; see [boot/README.md](../../boot/README.md)
for the host listener.

## Frames and encoding

`WireJson` is the only JSON configuration: `classDiscriminator = "type"`, `encodeDefaults = true`,
`explicitNulls = true`, `ignoreUnknownKeys = false`, `isLenient = false`.

```json
{"type":"response","id":0,"result":null}
{"type":"failure","id":0,"error":{"code":"bad_request","message":"..."}}
```

- A `Frame` is `Response(id, result)` or `Failure(id, error)`.
- The daemon emits `id` `0`; decoding accepts any `Long`.
- Malformed frame JSON or an unknown discriminator is `PROTOCOL`.
- Malformed params are `BAD_REQUEST`; a malformed result at the caller is `PROTOCOL`.
- Unknown fields, missing required fields and unknown enum values fail decoding. Fields with a
  declared default may be absent; all other fields are required.

`Handlers` converts a failure to a frame once: an `RpcException` keeps its code, any other throwable
becomes `INTERNAL` with `method: description` after `onUnexpected` records the original in the
daemon's `lastError`. `CancellationException` is rethrown.

`RpcError` is `{code, message}`. Error codes and their flags:

| Enum | Wire name | `mayHaveExecuted` | `transient` |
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

`mayHaveExecuted` is the retry contract: the App keeps an install claim when its request may have
run and treats a definite refusal as final. `transient` is exactly `UNAVAILABLE`, `DISCONNECTED`
and `TIMEOUT`. `Throwable.describe()` joins up to four cause messages, omitting the class name for
`RpcException`.

## Method table

`Methods` is the whole method set. `Params`/`Result` name the serializers in `Models.kt`. `Transport`
is `call` (JSON params), `callWithFile` (one descriptor) or `callWithFiles` (base APK then splits);
descriptor methods decode the same params JSON. `Mutating / exclusive` is
[`MutatingMethods`](../../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt): a listed method
takes the lifecycle gate before its handler runs, waits up to `EXCLUSIVE_TIMEOUT_MS` (5 s) and fails
with `UNAVAILABLE` when another exclusive operation holds the instance or the instance is
starting/stopping. Read-only methods bypass the gate. `Target / scope` names where the handler reads
or writes: **main** is the daemon's fixed main-user scope (`MainScope`, user 0), **target** is the
daemon target user (a managed profile), **device** is device-global state, **daemon** is the daemon
process, **catalogue** is the OEM `APP_INFO` provider, and **main packages** is the main-user package
service. `Session` is the attached App session allowed to call the method through the generic
dispatcher: **primary** is the managed-target App; **both** adds the main-user companion session;
**companion only** is the main-user companion session and the primary session is refused.

| Method | Params | Result | Transport | Target / scope | Mutating / exclusive | Session |
| --- | --- | --- | --- | --- | --- | --- |
| `system.hello` | `Unit` | `HelloResult` | `call` | daemon | no | both |
| `system.status` | `Unit` | `DaemonStatus` | `call` | daemon | no | both |
| `system.permissions` | `Unit` | `PermissionSnapshot` | `call` | main | no | primary |
| `system.policy` | `DevicePolicy` | `Unit` | `call` | main | yes | primary |
| `system.repair` | `Unit` | `PermissionSnapshot` | `call` | main | yes | primary |
| `vpn.restore` | `Unit` | `VpnRestoreResult` | `call` | main | yes | primary |
| `system.startActivity` | `StartActivityParams` | `Unit` | `call` | target | yes | primary |
| `system.reboot` | `Unit` | `Unit` | `call` | device | yes | primary |
| `system.stop` | `Unit` | `Unit` | `call` | main settings + daemon | yes | primary |
| `system.restart` | `Unit` | `Unit` | `call` | daemon | yes | primary |
| `display.baseline` | `DisplayBaselineParams` | `DisplayBaseline` | `call` | main | no | primary |
| `display.try` | `DisplayDensityParams` | `DisplayTrial` | `call` | main | yes | primary |
| `display.confirm` | `Unit` | `Unit` | `call` | main | yes | primary |
| `display.cancel` | `Unit` | `Unit` | `call` | main | yes | primary |
| `ifly.login` | `Unit` | `IflyLoginState` | `call` | OEM login provider | no | primary |
| `mdm.apps` | `Unit` | `MdmApps` | `call` | catalogue + main packages | no | primary |
| `mdm.rowWrite` | `MdmRow` | `Unit` | `call` | catalogue | yes | primary |
| `mdm.rowDelete` | `PackageParams` | `Unit` | `call` | catalogue | yes | primary |
| `mdm.install` | `MdmInstallParams` | `MdmInstalled` | `callWithFiles` | main packages | yes | primary |
| `mdm.uninstall` | `PackageParams` | `Unit` | `call` | main packages | yes | primary |
| `mdm.appListPlan` | `Unit` | `AppListPlan` | `callWithFile` | catalogue | no | primary |
| `mdm.appListApply` | `AppListApply` | `AppListSyncResult` | `callWithFile` | catalogue | yes | primary |
| `update.install` | `UpdateInstallParams` | `UpdateStatus` | `callWithFile` | main + target packages | yes | primary |
| `companion.setup` | `Unit` | `CompanionSetupResult` | `call` | main | yes | primary |
| `companion.remove` | `Unit` | `CompanionRemoveResult` | `call` | main | yes | primary |
| `managedProfile.delete` | `Unit` | `ManagedProfileDeleteResult` | `call` | target profile + main settings | yes | primary |
| `dock.open` | `Unit` | `Unit` | `call` | target | no | companion only |
| `tasks.recent` | `Unit` | `RecentTasks` | `call` | target | no | primary |
| `tasks.start` | `TaskParams` | `Unit` | `call` | target | no | primary |
| `tasks.remove` | `TaskParams` | `Unit` | `call` | target | no | primary |
| `usage.foreground` | `ForegroundSwitchesParams` | `ForegroundSwitches` | `call` | target | no | primary |

`update.install` updates the placements that exist: it always installs or updates the managed App and
updates the main Companion only when that placement is installed at call start. With the main
Companion installed it writes the target main-user self row, installs the main Companion from the
request stream through the framework install primitive (which ensures the install whitelist), reads
the installed build back and rewrites the row, sends the explicit catalogue refresh, installs the
managed App from the main Companion's installed source directory and schedules a daemon restart from
the managed installed path. With the main Companion absent it installs the managed App from the
request stream through the same primitive, sends the explicit catalogue refresh and schedules the
restart; it writes no main row and creates no main Companion. The target version is at least the
installed version of each placement that exists. Its result is
`UpdateStatus(phase, targetVersionCode, detail)`; a successful call returns `INSTALLED`. The exact
order and failure handling are in [installation.md](installation.md).

`companion.setup` installs and configures the main-user Companion and the main-user VPN protection
as one callee-scheduled operation. It is primary-only, holds the exclusive gate for the whole run
and carries no step or plan parameter. Its result is
`CompanionSetupResult(failures: List<CompanionSetupFailure>)`; an empty failure list means the main
Companion is installed and configured. Completed side effects are kept; the exact order, operation
journal and cleanup are in [daemon.md](daemon.md).

`dock.open` carries no parameters and no result value. It opens the fixed
`app.tekit/app.tekit.DockActivity` in the daemon's managed target and is companion-only; a primary
call is `PERMISSION_DENIED`. It is not an exclusive operation and writes no product, catalogue or
setting state. The generic `system.startActivity` remains the primary exclusive action with a
caller-chosen component; neither falls back to a main-user activity.

`vpn.restore` returns `VpnRestoreResult(failures: List<VpnRestoreFailure>)`, where
`VpnRestoreFailure(error: RpcError)` carries no stage. The daemon's internal restore stage
(`ALWAYS_ON`, `APP_OPS`, `CONFIRM_DIALOG`) stays inside the daemon and appears only in the error
message.

`companion.setup`, `companion.remove` and `managedProfile.delete` return a failure list of
`{error: RpcError}`. The three failure types (`CompanionSetupFailure`, `CompanionRemoveFailure`,
`ManagedProfileDeleteFailure`) and result types are separate. None exposes steps or a plan. The
exact handler order and result semantics are in [daemon.md](daemon.md) and
[removal.md](removal.md).

The complete wire method set is the rows above. Every daemon instance serves this table for its
managed target; main-user work is routed through `MainScope`, not through a second target.

### Capability DTOs

| DTO | Shape |
| --- | --- |
| `HelloResult` | `protocolVersion: Int`, `daemonVersionCode: Int`, `pid: Int`, `uid: Int`, `state: DaemonState` |
| `DaemonStatus` | `protocolVersion`, `pid`, `uid`, `state`, `daemonVersionCode`, `appUid`, `appConnected`, `cgroupDetached`, `lastError: String?` |
| `DaemonState` | `STARTING`, `SERVING`, `EXCLUSIVE`, `STOPPING` |
| `DevicePolicy` | `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `vpnEnabled`, `autoActivation`, `alwaysRunApps: List<String>` |
| `PermissionSnapshot` | `accessibility`, `vpnAppOp`, `alwaysOnVpn`, `lockdown` |
| `IflyLoginState` | `userId`, `schoolId`, `classId`, `grantType` (strings; `loggedIn` is `userId` non-empty and not `"0"`) |
| `UpdatePhase` | `IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`, `FAILED` |
| `UpdateStatus` | `phase`, `targetVersionCode`, `detail: String?` |
| `CompanionSetupResult` | `failures: List<CompanionSetupFailure>` |
| `CompanionSetupFailure` | `error: RpcError` |

`DevicePolicy.vpnEnabled` comes from the App's persisted `vpnWanted` when `AppConfig.toDevicePolicy`
is called. `autoActivation` is the managed App's intent; the daemon's main-user Ensure engine mirrors
it to `Settings.Global` under `AUTO_ACTIVATION_ENABLED_KEY` (`1`/`0`). The main-user Companion reads
that mirror; it does not persist `AppState`. `permissionSnapshot` semantics are in
[daemon.md](daemon.md).

`MdmRow` fields: `appId: Long`, `name`, `iconUrl: String?`, `packageName`, `downloadUrl`,
`type: Int`, `size: Long`, `versionCode: Int`, `versionName`, `signature`, `md5`, `rating: Float`.
Install, catalogue and app-list DTOs are in [mdm.md](mdm.md) and [installation.md](installation.md).

`AppState` is the Managed Primary's persisted product record ([state.md](state.md)), not a protocol
DTO: no generic or typed method accepts or returns it. The daemon receives `DevicePolicy` and the
operation parameters and reports the DTOs above.

`ForegroundSwitches(until, switches)` caps `switches` at `MAX_SWITCHES = 2000`; `RecentTask` carries
`taskId`, `packageName`, `baseActivity?`, `topActivity?`, `label?`, `lastActiveAt`, `running`.

## Session, identity and authorization

Every generic call carries only the caller UID (the binder identity); the daemon computes the caller
role from the attached sessions:

- `PRIMARY` = the managed-target App UID; it may call every generic method except companion-only
  operations. A primary call to `dock.open` is refused with `PERMISSION_DENIED`.
- `COMPANION` = the main-user App UID; it may call only `system.hello`, `system.status` and
  `dock.open`. A companion generic file call is refused with `PERMISSION_DENIED`.
- A UID matching neither session, or matching both, is refused with `PERMISSION_DENIED`.
- Before the first primary session exists, a generic call waits up to 20 s for it
  (`FIRST_SESSION_TIMEOUT_MS`), then is refused.
- The primary session's App UID is `AppSession.appUid` from the bridge reply for the daemon target;
  the companion session's App UID is the bridge reply for user 0. A companion session is published
  only after the primary session attaches.
- `companion.setup` is a primary-session generic call; its handler requires the primary session and
  holds the exclusive gate for its whole run. `dock.open` is the companion-only generic call and its
  handler also requires an attached companion session and the daemon's managed target.

Typed binder methods are outside the generic table and the exclusive gate; their role rules are in
[bridge.md](bridge.md). The method name is required and non-blank (`BAD_REQUEST` otherwise); an
unregistered name is `UNKNOWN_METHOD`.

The method table is fixed by `Methods`; adding a method requires a handler registration, a
`MutatingMethods` entry when the handler writes device/catalogue/package state, and matching App
serializers. The companion allowlist and the companion-only set in
[`CompanionMethods.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/CompanionMethods.kt) are
separate sets: the allowlist limits the companion session, and the companion-only set is refused
for the primary session.

## Version identity

| Value | Source | Reported by |
| --- | --- | --- |
| `PROTOCOL_VERSION` | `Endpoints.PROTOCOL_VERSION` | Bridge attach `protocolVersion`, `system.hello`, `system.status` |
| App `versionCode`/`versionName` | [`app/build.gradle.kts`](../../app/build.gradle.kts) | App build; `DaemonVersionCheck.appCode` is `BuildConfig.VERSION_CODE` |
| Daemon `VERSION_CODE`/`VERSION_NAME` | [`daemon/build.gradle.kts`](../../daemon/build.gradle.kts) `buildConfigField` | `DaemonVersion`; `system.hello` and `system.status` report `daemonVersionCode` |
| Rewriter certificate | `develop/release/cert/iflytek.pem` compiled into `BuildConfig.DEFAULT_REWRITER_PEM` in `:vpn` | device rewriter; host package staging in [release.md](release.md) |

The daemon reports the build compiled into the APK it was started from, not the attached App's
version. The App's handshake compares `HelloResult.daemonVersionCode` with its own
`BuildConfig.VERSION_CODE`: a lower or higher daemon code is a version mismatch; a matching code
runs the session steps. A release bump updates the App fields and both daemon fields together.

The bridge attach `protocolVersion` and `system.hello`'s `protocolVersion` both compare with
`Endpoints.PROTOCOL_VERSION`; a mismatch fails the attach call or the handshake.

## Upgrade notes

- Every peer (App, daemon, bootstrap helper, bridge AIDL) ships in one APK and one release. A
  protocol field, method, error, AIDL transaction or bridge key addition must land on all peers at
  once; there is no version negotiation beyond `PROTOCOL_VERSION` and the daemon version comparison.
- Frame shapes and `WireJson` options are frozen by the upgrade contract. A new DTO field is required
  unless it has a declared default; an older peer rejects a frame with an unknown field.
- Error codes are a closed enum; the App dispatches on `mayHaveExecuted` and `transient`, never on
  message text.
- The method table is the dispatch contract. A new write method belongs in `MutatingMethods`; the
  companion allowlist and companion-only set are explicit. Descriptor methods register on
  `FileHandlers` and use `callWithFile`/`callWithFiles`.
- `update.install`, `companion.setup` and the two removal methods have separate result types; a
  change to one does not change the others. `companion.setup` is exclusive; `dock.open` is
  non-exclusive and companion-only.
- The device rewriter's rewrite limits and JSON shapes are code constants in `:rewriter`; changing
  them changes the wire behavior of the OEM routes. See [rewriter-runtime.md](rewriter-runtime.md).

## Code paths

| Path | Role |
| --- | --- |
| `protocol/.../Endpoints.kt` | Constant table |
| `protocol/.../Methods.kt` | Method table and serializers |
| `protocol/.../Models.kt` | Wire DTOs |
| `protocol/.../Frames.kt`, `Errors.kt`, `Rpc.kt` | Frame codec, error codes, dispatch |
| `protocol/.../DaemonLaunch.kt` | Direct daemon command; `DaemonCommand` re-exports it |
| `daemon/.../MutatingMethods.kt` | Exclusive classification |
| `daemon/.../SessionAccess.kt`, `CompanionMethods.kt` | Session roles, companion allowlist and companion-only set |
| `daemon/.../companion/CompanionSetupHandlers.kt`, `CompanionSetupFlow.kt`, `CompanionSetupRecovery.kt` | `companion.setup` execution, proof, cleanup and journal |
| `daemon/.../companion/DockHandlers.kt` | Fixed companion-only `dock.open` |
| `daemon/.../DaemonServer.kt` | Generic dispatch, gate, descriptor close |
