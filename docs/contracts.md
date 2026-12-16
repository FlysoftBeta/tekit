# tekit contracts

The wire and state contracts shared by the App, `tekit-daemon` and `tekit-adb`. They are checked
against [`protocol`](../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt),
[`bridge`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl),
[`app-state`](../app/src/main/kotlin/app/tekit/state/AppState.kt) and
[`DaemonVersion`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonVersion.kt). A change here must
change every peer in the same release; the AIDL transaction order and the bridge attach keys are
append-only.

## Endpoints

[`Endpoints`](../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt) is the only constant
table:

| Constant | Value | Used for |
| --- | --- | --- |
| `PROTOCOL_VERSION` | `1` | Bridge attach and every handshake |
| `APP_PACKAGE` | `app.tekit` | App, self MDM row, self update |
| `USER_ID` | `0` | Main user; OEM provider access and main-user installs |
| `USER_ID_RANGE` | `100000` | App UID to user conversion in the App (normal app UIDs only) |
| `MAX_USER_ID` | `99999` | Highest accepted target user id |
| `SYSTEM_UID` | `1000` | Daemon UID and bridge caller check |
| `SHELL_UID` | `2000` | Bootstrap uid |
| `BRIDGE_AUTHORITY` | `app.tekit.bridge` | App's exported ContentProvider |
| `BRIDGE_METHOD_ATTACH` | `attach` | Attach request |
| `BRIDGE_METHOD_PROFILE_OWNER` | `profileOwner` | Profile owner query |
| `BRIDGE_EXTRA_*` | `daemon`, `protocolVersion`, `pid`, `uid` | Attach request keys ([Bridge attach](#bridge-attach)) |
| `BRIDGE_EXTRA_PROFILE_USER_ID` | `userId` | Profile owner query: the user whose owner is queried |
| `BRIDGE_REPLY_*` | `packageManager` … `session`, `userId` | Attach reply keys ([Bridge attach](#bridge-attach)) |
| `BRIDGE_REPLY_PROFILE_OWNER_KNOWN` | `ownerKnown` | Whether the profile owner query succeeded; false means unknown, not "no owner" |
| `BRIDGE_REPLY_PROFILE_OWNER` | `owner` | Flattened owner `ComponentName`; absent when there is no owner |
| `INSTANCE_LOCK_NAME` | `app.tekit.daemon` | Abstract socket of the single-instance lock |
| `DAEMON_NICE_NAME` | `tekit-daemon` | `app_process --nice-name`, cgroup name, logcat tag |
| `BOOTSTRAP_NICE_NAME` | `tekit-adb` | `app_process --nice-name`, logcat tag |
| `EXTRA_INSTALLER_APP_CONFIG` | `app.tekit.installer.APP_CONFIG` | Intent extra carrying the installer appConfig to `SettingsActivity` |
| `ENGINEER_MODE_PACKAGE` | `com.sprd.engineermode` | Vendor engineering mode |
| `ENGINEER_MODE_ACTIVITY` | `com.sprd.engineermode.EngineerModeActivity` | Activity to open |
| `ACCESSIBILITY_COMPONENT` | `app.tekit/app.tekit.EngineerModeActivationService` | Accessibility settings entry |
| `MDM_SERVICE_PACKAGE` | `com.iflytek.mdmservice` | Catalogue and helper-policy provider owner |
| `MDM_SERVICE_APP_INFO_AUTHORITY` | `com.iflytek.mdmservice.provider.AppInfoProvider` | `APP_INFO` catalogue |
| `MDM_SERVICE_HELPER_AUTHORITY` | `com.iflytek.mdmservice.provider.PolicyHelperProvider` | USB/Bluetooth policy rows |
| `MDM_STORE_PACKAGE` | `com.iflytek.mdmstore` | OEM allow-list database |
| `MDM_ADMIN_PACKAGE` | `com.iflytek.mdmadmin` | Local-admin login |
| `IFly_LOGIN_AUTHORITY` | `com.iflytek.iflylogin.userdata` | `cylogin.json` login state |
| `PACKAGE_INSTALLER_PACKAGE` | `com.android.packageinstaller` | Install session installer name |
| `INSTALL_WHITELIST_KEY` | `install_whitelist` | `Settings.Global` OEM install allow-list |
| `SELF_APP_ID` | `1922656` (`Long`) | tekit's own `APP_INFO.APP_ID` |
| `SELF_DOWNLOAD_PREFIX` | `https://api.changyan.com/tekit/apk/` | Self row download URL prefix |
| `PRIVATE_API_PATH` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b` | Path prefix of the boot host's private API |
| `NETWORK_HOST` | `api.changyan.com` | Boot host name |
| `NETWORK_PRIVATE_PORT` | `44752` | Boot host private listener |
| `NETWORK_STATUS_URL` | `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` | Boot network probe |
| `NETWORK_PASSTHROUGH_PATH` | `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` | Passthrough path |
| `NETWORK_PASSTHROUGH_URL` | `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` | Boot-network V7 relay |
| `NETWORK_STATUS_NETWORK` / `NETWORK_STATUS_ROLE` / `NETWORK_STATUS_VERSION` | `tekit` / `boot` / `1` | Expected status body fields |

The private paths and the status body are mirrored in
[`boot/rewriter/private.js`](../boot/rewriter/private.js).

Two OEM component names are not in `Endpoints`: `com.iflytek.mdmservice.receiver.MdmRefeshServiceData`
with action `com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA` for the catalogue refresh broadcast
sent by [`MdmCatalog`](../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt), and
`com.iflytek.mdmadmin/.ui.LoginActivity` for the local-admin entry opened by
[`TekitUiState`](../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt).

## Boot network passthrough

The boot-network API client uses the private passthrough
([`BootNetworkRelay`](../app/src/main/kotlin/app/tekit/BootNetworkRelay.kt)): `POST` of a
[`BootPassthroughRequest`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt) frame to
`NETWORK_PASSTHROUGH_URL`, answered with a `BootPassthroughResponse`:

| Frame | Field | Type |
| --- | --- | --- |
| request | `method` | `String`, `GET` or `POST` |
| request | `url` | `String`, an `https://api.changyan.com` URL |
| request | `headers` | `[[name, value], …]` |
| request | `bodyBase64` | `String?`, default `null` |
| reply | `status` | `Int`, the origin status |
| reply | `headers` | `[[name, value], …]` |
| reply | `bodyBase64` | `String` |

The boot host relays only `https://api.changyan.com`, caps the request body at 8 MiB and the origin
body at 16 MiB, and is reached with the same pinned certificate as the status probe. Its public
listener answers `/mdm/dev/queryApplicationByConditionV7` with 403
([`routes.js`](../boot/rewriter/routes.js)).

## Bridge attach

The daemon attaches to the App; the App never binds the daemon. A daemon instance has one target
user, supplied at startup as `boot [userId]` or `daemon [userId]`; without the argument it targets
user 0. It opens the App provider in that user, and that target is the session's user for the
lifetime of the daemon instance. The App derives its own user with
`Process.myUid() / Endpoints.USER_ID_RANGE` and returns it in the reply.

Request: `ContentProvider.call(Endpoints.BRIDGE_METHOD_ATTACH, null, extras)` on authority
`app.tekit.bridge`, opened through `IActivityManager.getContentProviderExternal`.

| Extra key | Type | Meaning |
| --- | --- | --- |
| `daemon` | `IBinder` | The daemon's `IDaemonService` |
| `protocolVersion` | `int` | `Endpoints.PROTOCOL_VERSION` |
| `pid` | `int` | Daemon pid, must be positive |
| `uid` | `int` | Daemon uid, must equal `Binder.getCallingUid()` |

[`BridgeProvider`](../app/src/main/kotlin/app/tekit/BridgeProvider.kt) accepts only caller uid
`1000` for both provider methods. `attach` requires all four extras (`SecurityException` otherwise);
a protocol mismatch or a non-positive pid is an `IllegalStateException`. Any other provider method
or operation throws `UnsupportedOperationException`. It stores the daemon in `DaemonRegistry` and
replies with:

| Reply key | Type | Daemon | Meaning |
| --- | --- | --- | --- |
| `packageManager` | `IBinder` | required | `IPackageManager` from the App's `ActivityThread` |
| `packageInstaller` | `IBinder` | required | `IPackageInstaller` from that `IPackageManager` |
| `windowManager` | `IBinder` | required | `IWindowManager` from the App's `window` lookup |
| `activityTaskManager` | `IBinder` | optional | `IActivityTaskManager` from `activity_task`; absent on Android 9 |
| `usageStatsManager` | `IBinder` | required | `IUsageStatsManager` from the App's `usagestats` lookup |
| `nativeLibraryDir` | `String` | not read | Always empty; a 2.1.0 daemon rejects a reply without it and must attach to be restarted from the current APK |
| `primaryAbi` | `String` | not read | Always empty; same purpose as `nativeLibraryDir` |
| `appUid` | `int` | required, `>= 0` | App's uid; the daemon's caller check |
| `userId` | `int` | required for a non-main target | The reply App's user; must equal the daemon target. An App that predates the key is accepted only when the target is user 0 |
| `packageName` | `String` | required | `app.tekit` |
| `sourceDir` | `String` | required | Installed APK path |
| `processSourceDir` | `String` | optional | APK path the App process was started from; differs from `sourceDir` when the process outlived a package replacement. App builds up to 2.2.0 do not send it, and a reply without it counts as a replaced process |
| `versionCode` | `int` | required | App version code |
| `versionName` | `String` | required | App version name |
| `signature` | `String` | required | Lower-case hex MD5 of the signer DER certificate |
| `md5` | `String` | required | Lower-case hex MD5 of the APK file |
| `size` | `long` | required | APK file size in bytes |
| `protocolVersion` | `int` | not read | Same protocol version |
| `session` | `long` | not read | Per-App-process random id |

[`AppBridge`](../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt) turns a missing required key,
an `appUid < 0`, a reply from another user, a missing `userId` for a non-main target or any malformed
reply into `PROTOCOL`. A daemon method call is accepted only when
`Binder.getCallingUid()` equals the attached session's `appUid`; otherwise the reply is
`PERMISSION_DENIED`.

The daemon's instance lock also answers its target user. A `boot` activation takes the instance over
when the holder targets another user, does not answer the target query for a non-main target,
reports no version or is older; an activation for the same target keeps a compatible holder and asks
it to attach again. `daemon` starts replace the instance. The lock protocol is described in
[`DaemonLock`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt). The App links the daemon
binder to death; a call or stream whose daemon binder dies fails with `DISCONNECTED`, and a call with
no daemon registered fails with `UNAVAILABLE`. A re-attach makes the new session current; the
previous attachment stays as a handoff fallback.

### Bridge profile owner query

The provider's `profileOwner` method requires the same caller uid `1000` and an extras bundle with
`userId` (`int`, the profile user whose owner is queried); a missing extras bundle or key is a
`SecurityException`. It does not attach or replace the daemon session. The request is:

| Extra key | Type | Meaning |
| --- | --- | --- |
| `userId` | `int` | The user whose profile owner is queried |

The App checks that its own `device_policy` service binder exists, then calls the hidden
`DevicePolicyManager.getProfileOwnerAsUser(int)` through reflection. A missing service, failed
reflection or failed call answers a failed query. The reply is:

| Reply key | Type | Meaning |
| --- | --- | --- |
| `ownerKnown` | `Boolean` | Required for a successful query; false when the App could not query the owner |
| `owner` | `String` | Flattened `ComponentName`; omitted when the successful query found no owner |

A missing `ownerKnown` key is a failed query. `ownerKnown=true` with no `owner` means no owner;
`ownerKnown=false` is never an absent owner. The daemon consults the App only when its own device
policy query failed; a successful local query, including one that finds no owner, is final.

## AIDL

[`IDaemonService`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl) is declared in this
order, which is the transaction order. New methods go at the end only.

| Transaction | Method | Behaviour |
| --- | --- | --- |
| 1 | `oneway void call(String method, String paramsJson, IDaemonCallback callback)` | One JSON-RPC method |
| 2 | `oneway void callWithFile(String method, String paramsJson, in ParcelFileDescriptor file, IDaemonCallback callback)` | Method with one descriptor |
| 3 | `oneway void callWithFiles(String method, String paramsJson, in ParcelFileDescriptor[] files, IDaemonCallback callback)` | Method with a base APK followed by its splits |
| 4 | `String openTaskSnapshot(int taskId, out ParcelFileDescriptor[] snapshot)` | Synchronous; returns an encoded frame |
| 5 | `oneway void startLogStream(in ParcelFileDescriptor sink, IDaemonCallback callback)` | Streams logcat until the reader closes |
| 6 | `oneway void startDmesgStream(in ParcelFileDescriptor sink, IDaemonCallback callback)` | Copies one `dmesg -r` snapshot, then closes |
| 7 | `oneway void startLogcatDump(in ParcelFileDescriptor sink, IDaemonCallback callback)` | Copies the whole logcat buffer, then closes |

[`IDaemonCallback`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl) has one method:
`oneway void onFrame(String frame)`, delivered at most once per call or stream.

`openTaskSnapshot` is the only synchronous transaction: the descriptor travels in it, so the reply
is an encoded [`Frame`](../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt). The descriptor
carries the task snapshot as JPEG. The caller passes a one-element array (otherwise `BAD_REQUEST`)
and owns the descriptor it receives. A task without a snapshot is `NOT_FOUND`.

[`DaemonServer`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) handles `call`,
`callWithFile` and `callWithFiles` in this order: a call without a callback is dropped; the call
waits up to 20 s for the first session; a caller other than the session's `appUid` is
`PERMISSION_DENIED`; a blank method name or a missing descriptor is `BAD_REQUEST`; an exclusive
method takes the gate ([Method table](#method-table)); then the params JSON is parsed
(`BAD_REQUEST` when unparsable) and the method is looked up (`UNKNOWN_METHOD` when absent). For a
file method the handler lookup comes before the parse. The three log streams only check the
callback, the caller uid and the descriptor; `openTaskSnapshot` checks the caller uid and its
one-element descriptor array.
[`DaemonClient`](../app/src/main/kotlin/app/tekit/DaemonClient.kt) waits 30 s for a reply
(`TIMEOUT` after that, `DISCONNECTED` when the binder dies) unless the caller passes a longer
deadline: install and update calls pass a deadline that covers their install timeout,
`mdm.appListPlan` and `mdm.appListApply` pass 60 s and 300 s, and `system.restart` passes
`Methods.RESTART_TIMEOUT_MS` (120 s, the daemon's handoff wait) plus 10 s. The profile helpers
extend their deadlines over the daemon waits: `profileStatus` uses the 30 s default, `profileEnsure`
passes the request's `timeoutMs` plus 30 s, `profileInstallSelf` passes twice `timeoutMs` plus 30 s
(readiness and install), and `profileActivate` passes `Methods.RESTART_TIMEOUT_MS` plus 30 s.
`openTaskSnapshot` has its own 3 s timeout.

### File descriptor rules

- `callWithFile` carries one descriptor; `callWithFiles` carries at least one, and a `null` element
  makes the whole call `BAD_REQUEST`. `mdm.install` takes 1 to 64 files; `update.install`,
  `mdm.appListPlan` and `mdm.appListApply` take exactly one.
- The App passes the read end of a reliable pipe for `mdm.install`, `mdm.appListPlan`,
  `mdm.appListApply` and `update.install` and writes the bytes from another thread. The daemon
  reads it and never writes into it; for an install it calls `checkError()` after the last byte,
  so a writer that closed with an error fails the call.
- `DaemonClient` closes the App's descriptor after the binder call in every outcome. The daemon
  closes its received descriptor in `DaemonServer.submit` after the handler and before the reply.
  Handlers that read a descriptor use a duplicate, so the server's close is the only close of the
  original.
- A log stream sink is the exception: once `startLogStream`/`startDmesgStream`/`startLogcatDump`
  accepts it, the stream owns it and closes it exactly once. `DaemonServer` closes it only when the
  request is rejected (no callback, wrong uid). The App closes its read end to end a logcat stream.

## Frames

```json
{"type":"response","id":0,"result":null}
{"type":"failure","id":0,"error":{"code":"unavailable","message":"..."}}
```

`type` is the only discriminator. `WireJson` uses `classDiscriminator = "type"`,
`encodeDefaults = true`, `explicitNulls = true`, `ignoreUnknownKeys = false`, `isLenient = false`.
Unknown fields, missing required fields and unknown enum values are rejected: a malformed frame is
`PROTOCOL`, malformed params are `BAD_REQUEST`, a malformed result is `PROTOCOL`. The daemon writes
`id` `0`; the field is reserved for correlating a call. The daemon converts a handler failure to a
frame exactly once in `Handlers`: an `RpcException` keeps its code, anything else becomes `INTERNAL`
after `onUnexpected` records the stack.

## Error codes

| Code | Wire name | `mayHaveExecuted` | `transient` |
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

`transient` is exactly `UNAVAILABLE`, `DISCONNECTED` and `TIMEOUT`. Consumers use the code and
`mayHaveExecuted`, not the message text: an install claim survives an `INSTALL` failure whose
request may have executed and is dropped for a definite failure; a failed row write drops the claim,
and a failed post-install row correction keeps it.

## Method table

[`Methods`](../protocol/src/main/kotlin/app/tekit/protocol/Methods.kt) is the JSON-RPC table. The
`fd` column names the AIDL entry and the direction.

| Method | Params | Result | fd | Exclusive |
| --- | --- | --- | --- | --- |
| `system.hello` | `Unit` | `HelloResult` | — | no |
| `system.status` | `Unit` | `DaemonStatus` | — | no |
| `system.permissions` | `Unit` | `PermissionSnapshot` | — | no |
| `system.repair` | `Unit` | `PermissionSnapshot` | — | yes |
| `system.policy` | `DevicePolicy` | `Unit` | — | yes |
| `vpn.restore` | `Unit` | `VpnRestoreResult` | — | yes |
| `system.startActivity` | `StartActivityParams` | `Unit` | — | yes |
| `system.reboot` | `Unit` | `Unit` | — | yes |
| `system.stop` | `Unit` | `Unit` | — | yes |
| `system.restart` | `Unit` | `Unit` | — | yes |
| `display.baseline` | `DisplayBaselineParams` | `DisplayBaseline` | — | no |
| `display.try` | `DisplayDensityParams` | `DisplayTrial` | — | yes |
| `display.confirm` | `Unit` | `Unit` | — | yes |
| `display.cancel` | `Unit` | `Unit` | — | yes |
| `ifly.login` | `Unit` | `IflyLoginState` | — | no |
| `mdm.apps` | `Unit` | `MdmApps` | — | no |
| `mdm.rowWrite` | `MdmRow` | `Unit` | — | yes |
| `mdm.rowDelete` | `PackageParams` | `Unit` | — | yes |
| `mdm.install` | `MdmInstallParams` | `MdmInstalled` | `callWithFiles`, App→daemon | yes |
| `mdm.uninstall` | `PackageParams` | `Unit` | — | yes |
| `mdm.reconcile` | `MdmReconcileParams` | `MdmReconcileResult` | — | yes |
| `mdm.appListPlan` | `Unit` | `AppListPlan` | `callWithFile`, App→daemon | no |
| `mdm.appListApply` | `AppListApply` | `AppListSyncResult` | `callWithFile`, App→daemon | yes |
| `update.install` | `UpdateInstallParams` | `UpdateStatus` | `callWithFile`, App→daemon | yes |
| `teardown` | `TeardownParams` | `TeardownResult` | — | yes |
| `tasks.recent` | `Unit` | `RecentTasks` | — | no |
| `tasks.start` | `TaskParams` | `Unit` | — | no |
| `tasks.remove` | `TaskParams` | `Unit` | — | no |
| `usage.foreground` | `ForegroundSwitchesParams` | `ForegroundSwitches` | — | no |
| `profile.status` | `Unit` | `ProfileStatus` | — | no |
| `profile.ensure` | `ProfileEnsureParams` | `ProfileEnsureResult` | — | yes |
| `profile.installSelf` | `ProfileInstallSelfParams` | `InstalledPackage` | — | yes |
| `profile.activate` | `ProfileActivateParams` | `Unit` | — | yes |

The param and result shapes are the serializers in
[`Models`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt). "Exclusive" is
[`MutatingMethods.requiresExclusive`](../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt).
A mutating method waits up to 5 s (`EXCLUSIVE_TIMEOUT_MS`) for a running exclusive operation and is
refused with `UNAVAILABLE` while another exclusive holds the instance or the instance is
starting/stopping. Read-only methods bypass the gate.

### Main-user target scope

A daemon serves the main user's policy, permission, repair, VPN, display and self-update state only
when its target user is user 0. The handlers for `system.policy`, `system.permissions`,
`system.repair`, `vpn.restore`, `display.baseline`, `display.try`, `display.confirm`,
`display.cancel`, `teardown` and `update.install` call
[`DaemonRuntime.requireMainTarget`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
which refuses a non-main target with `PERMISSION_DENIED`; the refusal message names the operation
and the daemon target.
[`MainScopedMethods`](../daemon/src/main/kotlin/app/tekit/daemon/MainScopedMethods.kt) holds the
method list and builds the refusal. The target check runs before the operation reads its ensure
engine, attachment or plan. A non-main daemon has no ensure engine; its ensure handlers still
answer `PERMISSION_DENIED` because the target check precedes the engine lookup. `BootCoordinator`
measures the display baseline only for a main-target daemon.

`system.stop`, `system.restart`, `system.reboot`, `system.startActivity`, `profile.*`, `mdm.*`,
`ifly.login`, tasks and usage are outside the rule and keep their own target semantics.
`profile.installSelf` is outside this rule and remains subject to the profile methods' separate
main-target requirement, which returns `BAD_REQUEST` on a non-main target. The check follows the
daemon target, not the App runtime role. No request-scoped main session, companion session or
explicit main-scoped RPC carries the main target to a daemon targeting another user; the daemon
target alone decides.

The catalogue and the package are separate interfaces: `mdm.rowWrite` and `mdm.rowDelete` change only
`APP_INFO`, `mdm.apps` reads it with the main user's installed versions, `mdm.install` installs only
a main-user package whose row already exists with the same version, and `mdm.uninstall` uninstalls
only the main-user package. A system-app uninstall leaves the row in place; a managed uninstall calls `mdm.uninstall` and then
`mdm.rowDelete`. `mdm.appListPlan` only reads the catalogue and computes the plan;
`mdm.appListApply` writes and deletes only the selected rows. Neither installs nor uninstalls a
package.

The daemon's target user applies to Settings.Secure and the settings-provider `_user` argument,
package queries and enabled settings, display density, recent tasks, usage foreground and
`system.startActivity`; `Settings.Global` is device-wide. `update.install` requires the main target
and writes and rolls back the self row; `mdm.*`, `ifly.login` and the MDM catalogue use the main
user, and `mdm.install` and `mdm.uninstall` act only on the main user. The profile methods are
served only while the daemon targets user 0; another target is `BAD_REQUEST`.
`profile.installSelf` acts on the managed profile user named by `profileUserId`, not on the daemon
target; `profile.activate` starts a replacement daemon targeting that user.

`AppListPayload` carries `dataList` and `keepPackages`; the App sends
`managedApps + mdmScope + installClaims` package names as the keep set. Every catalogue row absent
from `dataList`, not in `keepPackages` and not `app.tekit` is a deletion candidate;
`mdm.appListApply` deletes only the selected ones. `mdm.reconcile` applies its own narrower scope
rule for the startup cleanup.

Continuous logging uses the AIDL streams; there is no JSON-RPC log method.

`system.policy` is the idempotent desired state. The mutating one-shot methods are ops: `vpn.restore`,
`teardown`, install/update, display changes and stop/restart. The App sends an op only with a live
daemon session and keeps no local op queue. `teardown` is the one exception: without a daemon the App
offers a partial manual uninstall that can only drive the system uninstaller and leaves system
settings behind.

`DevicePolicy` is `{usbDebugging, allowDocumentsUi, allowBluetooth, vpnEnabled, alwaysRunApps}`.
`vpnEnabled` is the App's master intent; the daemon never changes it. While it is `false`, the
three VPN ensurers return without writing. The one-shot cleanup is the separate `vpn.restore` op: it
returns the failed items, and the App stops its VPN only when that list is empty.
`VpnRestoreResult` is `{failures: [{step, error}]}` with step `ALWAYS_ON`, `APP_OPS` or
`CONFIRM_DIALOG` and `error` an `RpcError`. `PermissionSnapshot` is the four gates `accessibility`,
`vpnAppOp`, `alwaysOnVpn` and `lockdown`.

## Managed profile

The profile methods operate on the managed child users of user 0. `profile.status`,
`profile.ensure`, `profile.installSelf` and `profile.activate`
([`ProfileHandlers`](../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileHandlers.kt)) are
served only when the daemon target is the main user; any other target is `BAD_REQUEST`. They require
an attached App session and return `UNAVAILABLE` without it; `profile.installSelf` and
`profile.activate` also require the session package to be `app.tekit` (`PERMISSION_DENIED`
otherwise). `profile.status` is read-only; `profile.ensure`, `profile.installSelf` and
`profile.activate` are exclusive. Process behavior is in
[architecture.md](architecture.md#managed-profile).

`ProfileStatus` describes the managed child with the lowest user id; the fields are:

| Field | Type | Meaning |
| --- | --- | --- |
| `parentUserId` | `Int` | Always user 0 |
| `profileUserId` | `Int?` | The selected managed child; null when none exists |
| `managed` | `Boolean` | A managed child exists |
| `ownerKnown` | `Boolean` | False when the owner query failed; never means "no owner" |
| `owner` | `String?` | Flattened `ComponentName`; null when `ownerKnown=true` finds none or when unknown |
| `enabled` | `Boolean` | `FLAG_DISABLED` is clear |
| `quietMode` | `Boolean` | `FLAG_QUIET_MODE` is set |
| `initialized` | `Boolean` | `FLAG_INITIALIZED` is set |
| `running` | `Boolean` | `UserManager.isUserRunning` for the profile |
| `unlocked` | `Boolean` | `UserManager.isUserUnlocked` for the profile |
| `packageInstalled` | `Boolean` | `app.tekit` is installed in the profile |
| `installedVersionCode` | `Int?` | Installed `app.tekit` version code |
| `installedVersionName` | `String?` | Installed version name; the version code string when blank |
| `sourceDir` | `String?` | Installed base APK path |
| `canCreate` | `Boolean` | `FEATURE_MANAGED_USERS` and `canAddMoreManagedProfiles(0, false)`; false when the query fails or a profile exists |
| `conflict` | `String?` | Null or `multiple`, `owner_unknown`, `owner_present`, `disabled`, `quiet` |

Without a managed profile, `profileUserId` and the package fields are null; `managed`, `enabled`,
`quietMode`, `initialized`, `running`, `unlocked` and `packageInstalled` are false, `canCreate` is
computed as above, `ownerKnown` is true with no owner, and `conflict` is null. Conflicts are checked
in the order `multiple`, `owner_unknown`, `owner_present`, `disabled`, `quiet`. `owner_present`
means an owner string is present; `owner_unknown` means the owner query failed.

`ProfileEnsureParams` is `{name: String, timeoutMs: Long}`;
`ProfileInstallSelfParams` is `{profileUserId: Int, timeoutMs: Long}`;
`ProfileActivateParams` is `{profileUserId: Int}` and has no timeout, and its result is `Unit`. The
bounds are:

| DTO | Field | Rule |
| --- | --- | --- |
| `ProfileEnsureParams` | `name` | Nonblank; blank is `BAD_REQUEST` |
| `ProfileEnsureParams` | `timeoutMs` | 1 to 120000 ms; outside is `BAD_REQUEST` |
| `ProfileInstallSelfParams` | `profileUserId` | 1 to 99999; outside is `BAD_REQUEST` |
| `ProfileInstallSelfParams` | `timeoutMs` | 1 to 600000 ms; outside is `BAD_REQUEST` |
| `ProfileActivateParams` | `profileUserId` | 1 to 99999; outside is `BAD_REQUEST` |

`ProfileEnsureResult` is `{created: Boolean, status: ProfileStatus}`. `created` is true only when
this call created the profile; adoption and a conflict report false. `profile.ensure` returns a
conflict as a normal result and changes nothing; with no managed child it creates one and sets no
owner, and with one child it adopts only when the owner is known to be absent, the profile is
enabled and it is not quiet.

`profile.installSelf` requires the attached session package to be `app.tekit`
(`PERMISSION_DENIED` otherwise) and the target to be an enabled, non-quiet managed child of user 0
with a known absent owner (`BAD_REQUEST` otherwise). A same-version profile install returns the
installed facts unchanged; a higher installed version, a different or unreadable signing certificate,
or a split APK in the profile or main user is `BAD_REQUEST`. The call writes the global
`install_whitelist`, installs the session's APK into the profile user with the App-supplied package
services and installer package `com.android.packageinstaller`, confirms PackageManager reports at
least the session version, and returns `InstalledPackage` read from that user. It writes no MDM row,
sends no refresh and does not change the MDM scope. Readiness waits use `timeoutMs`: an expired wait
is `TIMEOUT`, and a user the system does not start is `INTERNAL`.

`profile.activate` requires the attached session package to be `app.tekit` (`PERMISSION_DENIED`
otherwise) and the requested profile user to be an enabled, non-quiet managed child of user 0 with a
known absent owner; the profile user must be running, unlocked and not reporting `initialized=false`,
and `app.tekit` in that user must be installed with the session's version code, the session's signing
certificate and no split APKs. Any failed check is `BAD_REQUEST` with the specific refusal; an
unknown owner is not accepted as absent. The call changes no profile or package state. After the
checks it starts a replacement daemon targeting the profile. The old daemon keeps serving until the
replacement requests the instance; success means that request happened, after which the old daemon
schedules its exit. A replacement that cannot start or does not request the instance is `INTERNAL`
and leaves the old daemon serving.

`InstalledPackage` is `{packageName: String, versionCode: Int, versionName: String, sourceDir:
String}`; `packageName` is `app.tekit` and `versionName` falls back to the version code string when
blank.

## Installer appConfig

The host installer config's `appConfig` member is opaque JSON. The installer
([`boot/installer/pipeline.js`](../boot/installer/pipeline.js)) writes its source text to a
temporary file, pushes it to `/data/local/tmp/tekit-installer-app-config.json` and passes that path
to the bootstrap helper as `--app-config <path>`. The helper
([`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)) reads those bytes,
Base64-encodes them without line wrapping and starts the App with
`am start -W -n app.tekit/.SettingsActivity --es app.tekit.installer.APP_CONFIG <base64>`. A missing,
unreadable or larger-than-64 KiB file fails the bootstrap. The installer removes the pushed file
afterwards.

[`SettingsActivity`](../app/src/main/kotlin/app/tekit/SettingsActivity.kt) passes a non-empty extra to
`ProductRuntime.applyInstallerConfig`, which decodes standard Base64
([`InstallerAppConfig`](../app/src/main/kotlin/app/tekit/state/InstallerAppConfig.kt)) and then a
strict [`AppConfig`](../app/src/main/kotlin/app/tekit/state/AppState.kt) JSON document (the `config`
object of [the state file](#state-file-app-statejson-version-2)). Unknown fields and malformed JSON
are errors; absent fields keep their defaults; `logCollect.postTriggerSeconds` and
`logCollect.retentionDays` are accepted and ignored. The decoded config is applied only when
`app-state.json` did not exist when the App process started, and at most once per process; an
existing record is never overwritten. A payload that fails to decode is logged and ignored. The
installer and the helper never decode the payload, so the App is its only validator.

## Boot network status

The device proves it reaches the boot host over TLS with the rewriter certificate pinned:

```text
GET https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status
200 application/json;charset=utf-8
{"network":"tekit","role":"boot","version":1}
```

`boot/rewriter` serves it on `listen.privatePort` (default `44752`); other paths on that listener
are 404 and other methods 405. The device-side
[`BootNetworkProbe`](../app/src/main/kotlin/app/tekit/BootNetworkProbe.kt) trusts only the combined
`iflytek.pem` certificate compiled into the build. An unreachable host is `Disconnected`; a
different certificate, a non-200 answer or a body that does not match the three fields is
`Uncertain`; only a matching body is `Connected`.

## State file: `app-state.json` version 2

[`AppState`](../app/src/main/kotlin/app/tekit/state/AppState.kt) is the App-owned product state
record. It lives at device-protected `files/app-state.json` (storage is resolved through
`createDeviceProtectedStorageContext()`) and only the App's main process
(`Application.getProcessName() == packageName`) reads or writes it. User files such as the mihomo
profile and the log buffer are separate.

The default record:

```json
{
  "version": 2,
  "config": {
    "blockTelemetry": true,
    "useLocalPolicy": true,
    "localPolicy": {
      "teaManage": true,
      "userStrategy": true,
      "devStrategy": true,
      "wobSite": true,
      "appSite": true
    },
    "usbDebugging": false,
    "allowDocumentsUi": false,
    "allowBluetooth": false,
    "alwaysRunApps": [],
    "autoActivation": true,
    "findProcess": false,
    "logCollect": {
      "enabled": false,
      "bootTrigger": false,
      "keywords": [],
      "presets": [],
      "windows": {},
      "bufferMegabytes": 64
    }
  },
  "vpnWanted": true,
  "managedApps": [],
  "mdmScope": [],
  "installClaims": [],
  "appListBlocklist": [],
  "display": {"baseDensity": null, "targetDensity": null, "trial": null},
  "update": {
    "phase": "IDLE",
    "targetVersionCode": 0,
    "targetMd5": "",
    "startedAt": 0,
    "detail": null
  },
  "logFilter": {"sources": ["LOGCAT", "DMESG"], "levels": [], "keywords": []}
}
```

| Field | Type | Default | Meaning |
| --- | --- | --- | --- |
| `version` | `Int` | `2` | `AppStateCodec.CURRENT_VERSION` |
| `config.blockTelemetry` | `Boolean` | `true` | App-side |
| `config.useLocalPolicy` | `Boolean` | `true` | App-side |
| `config.localPolicy.{teaManage,userStrategy,devStrategy,wobSite,appSite}` | `Boolean` | `true` | App-side local-policy routes |
| `config.usbDebugging` | `Boolean` | `false` | `DevicePolicy` |
| `config.allowDocumentsUi` | `Boolean` | `false` | `DevicePolicy` |
| `config.allowBluetooth` | `Boolean` | `false` | `DevicePolicy` |
| `config.alwaysRunApps` | `List<String>` | `[]` | `DevicePolicy` |
| `config.autoActivation` | `Boolean` | `true` | App-side |
| `config.findProcess` | `Boolean` | `false` | App-side |
| `config.logCollect.enabled` | `Boolean` | `false` | Log collection on |
| `config.logCollect.bootTrigger` | `Boolean` | `false` | Boot trigger on |
| `config.logCollect.keywords` | `List<String>` | `[]` | Keyword triggers |
| `config.logCollect.presets` | `List<String>` | `[]` | Preset triggers |
| `config.logCollect.windows` | `Map<String, {before: Int?, after: Int}>` | `{}` | Lines kept per trigger |
| `config.logCollect.bufferMegabytes` | `Int` | `64` | Log buffer size |
| `vpnWanted` | `Boolean` | `true` | VPN master intent |
| `managedApps` | `List<String>` | `[]` | Managed packages |
| `mdmScope` | `List<String>` | `[]` | Packages in the MDM scope |
| `installClaims` | `List<{packageName: String, versionCode: Int, claimedAt: Long}>` | `[]` | Installs whose result is unknown |
| `appListBlocklist` | `List<String>` | `[]` | Application-list review blocklist |
| `display.baseDensity` | `Int?` | `null` | Panel baseline |
| `display.targetDensity` | `Int?` | `null` | Chosen density |
| `display.trial` | `{density: Int, startedAt: Long}?` | `null` | Unconfirmed density trial |
| `update.phase` | `UpdatePhase` | `IDLE` | Self-update phase |
| `update.targetVersionCode` | `Int` | `0` | Self-update target |
| `update.targetMd5` | `String` | `""` | Self-update target APK MD5 |
| `update.startedAt` | `Long` | `0` | Self-update start |
| `update.detail` | `String?` | `null` | Why a settled update did not complete |
| `logFilter.sources` | `Set<LogSource>` | `["LOGCAT","DMESG"]` | Log page sources |
| `logFilter.levels` | `Set<LogLevel>` | `[]` | `VERBOSE` … `FATAL`; empty does not filter |
| `logFilter.keywords` | `List<String>` | `[]` | Empty does not filter |

- `logCollect.windows` maps a trigger (`BOOT`, `MANUAL`, `KEYWORD:<keyword>`, `PRESET:<preset>`) to the
  logcat lines kept before and after it; `before: null` is the whole system buffer and an absent
  trigger uses `{before: 1000, after: 500}`.
- `vpnWanted` is the App's VPN master intent. `AppConfig.toDevicePolicy(vpnEnabled)` is the only
  value the daemon receives; it carries `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`,
  `vpnEnabled` and `alwaysRunApps`. Telemetry, local policy, auto-activation, process lookup and log
  collection stay in the App. A fresh install's `config` comes from the
  [installer appConfig](#installer-appconfig).
- `installClaims` record an install whose result is unknown. A claim whose package reaches the
  target version is settled at once; one whose package is absent or below the target is settled
  after 10 minutes (`InstallClaimSettlement.CLAIM_TTL_MS`); an unknown PackageManager query keeps
  the claim.
- `update.phase` is the `UpdatePhase` enum name (`IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`,
  `FAILED`). It is the crash-recovery record for self update.
- `display` is the App-persisted density record. The App writes the trial before calling
  `display.try` and clears it on confirm/cancel. On the Console, start or attach settles a
  surviving trial through the daemon: `display.cancel`, then, when a recorded base exists and the
  device still reports the trial density or reports no density, `display.try` with the recorded
  base and `display.confirm`. A non-Console role leaves the record for a later Console process.
  The daemon owns the ten-second timer and the exit-hook rollback; the persisted record is the
  recovery evidence when the daemon was killed.
- `appListBlocklist` is written by `ProductRuntime.updateAppListBlocklist`; the review starts every
  change of a blocklisted package unselected and moves it to the end. It does not enter
  `keepPackages` and does not change the catalogue directly.

[`AppStateCodec`](../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt) decodes strictly:
malformed JSON, unknown fields, a missing or non-integer version, a version newer than 2, or a
version with no upgrade step are errors; absent fields take their defaults. The only upgrade is
version 1 → 2, which drops `logCollect.postTriggerSeconds` and `logCollect.retentionDays`.
[`AppStateStore`](../app/src/main/kotlin/app/tekit/state/AppStateStore.kt) moves an upgraded
original to `files/backup/app-state.json.v<old>` before writing the new record, and moves an
unreadable record to `files/backup/app-state.json.corrupt-<epochMs>` (with a `-<n>` suffix on a name
clash) and starts from defaults. Writes use a sibling `app-state.json.tmp`, `fsync`, then an atomic
rename. The store serializes reads, writes and `update {}` with one lock, and `ProductRuntime`
publishes an immutable snapshot after each write.

Daemon statelessness: the daemon never reads `app-state.json`; its in-memory state and restart
behavior are described in
[architecture.md](architecture.md#app-state-and-daemon-statelessness).

## Profile journal

The runtime role is derived, not stored (see
[architecture.md](architecture.md#app-runtime-role)). The profile journal is a separate
device-protected file, `files/profile-journal.json`, with its own version and no part of
`app-state.json`. [`ProfileJournal`](../app/src/main/kotlin/app/tekit/ProfileJournal.kt) has these
fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `version` | `Int` | Required numeric version; must equal `1` (`ProfileJournal.CURRENT_VERSION`) |
| `phase` | `ProfileJournalPhase` | Required; one of `NONE`, `PREPARED`, `ACTIVATION_REQUESTED`, `HANDED_OFF` |
| `profileUserId` | `Int?` | Managed profile user; null when absent |
| `managedVersionCode` | `Int?` | Version code of the App installed in that profile; null when absent |
| `managedVersionName` | `String?` | Version name of that App; null when absent |
| `parentUserId` | `Int?` | Parent user; null when absent |
| `updatedAt` | `Long` | Default `0`; timestamp used by recovery |

[`ProfileJournalCodec`](../app/src/main/kotlin/app/tekit/ProfileJournal.kt) encodes and decodes
strict JSON: the version must be present, numeric and current; malformed JSON, unknown fields, a
missing phase and another version are rejected. [`ProfileJournalStore`](../app/src/main/kotlin/app/tekit/ProfileJournalStore.kt)
serializes `load`, `save` and `update` under one lock. `load` never throws and treats a missing,
unreadable, malformed, unknown-version or unknown-field record as `NONE`; `save` and `update` write an
fsynced sibling temp file followed by an atomic replacement rename. The App reads the journal once at
process start to resolve the role; no onboarding UI or App flow writes it.

## Version identity

[`DaemonVersion`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonVersion.kt) reports the version
compiled into the APK the daemon was started from, not the attached App's version.

| Constant | Source |
| --- | --- |
| `PROTOCOL_VERSION` | `Endpoints` |
| App `versionCode` / `versionName` | `app/build.gradle.kts` |
| Daemon `VERSION_CODE` / `VERSION_NAME` | `daemon/build.gradle.kts` (`buildConfigField`) |

A release bumps the two App fields and the two daemon fields together.
[`DaemonVersionCheck`](../app/src/main/kotlin/app/tekit/DaemonVersionCheck.kt) compares
`HelloResult.daemonVersionCode` with the App's code: for the Console, older permits one
`system.restart`, newer is reported and never restarted, equal runs the handshake steps. A
non-Console process never restarts an older daemon.
