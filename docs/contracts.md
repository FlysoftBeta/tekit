# tekit contracts

The wire and state contracts shared by the App, `tekit-daemon` and `tekit-adb`. They are checked
against [`protocol`](../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt),
[`bridge`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl),
[`app-state`](../app/src/main/kotlin/app/tekit/state/AppState.kt). A change here must
change every peer in the same release; the AIDL transaction order and the bridge attach keys are
append-only.

## Endpoints

[`Endpoints`](../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt) is the only constant
table:

| Constant | Value | Used for |
| --- | --- | --- |
| `PROTOCOL_VERSION` | `1` | Bridge attach and every handshake |
| `APP_PACKAGE` | `app.tekit` | App, self MDM row, self update |
| `USER_ID` | `0` | Main's Android user; targeted provider calls use their explicit user id |
| `SYSTEM_APP_ID` | `1000` | System caller check for the instance lock and bridge |
| `SYSTEM_UID` | `1000` | System UID in user 0 |
| `SHELL_UID` | `2000` | Bootstrap uid |
| `BRIDGE_AUTHORITY` | `app.tekit.bridge` | App's exported ContentProvider |
| `BRIDGE_METHOD_ATTACH` | `attach` | The provider's only method |
| `BRIDGE_EXTRA_*` | `daemon`, `protocolVersion`, `pid`, `uid` | Attach request keys ([Bridge attach](#bridge-attach)) |
| `BRIDGE_REPLY_*` | `packageManager` … `session` | Attach reply keys ([Bridge attach](#bridge-attach)) |
| `BRIDGE_REPLY_NOT_HYDRATED` | `notHydrated` | Main's attach reply: the App's persisted `notHydrated` declaration |
| `INSTANCE_LOCK_NAME` | `app.tekit.daemon` | Abstract socket of the single-instance lock |
| `DAEMON_NICE_NAME` | `tekit-daemon` | `app_process --nice-name`, cgroup name, logcat tag |
| `BOOTSTRAP_NICE_NAME` | `tekit-adb` | `app_process --nice-name`, logcat tag |
| `COMPANION_PROFILE_NAME` | `tekit companion` | Stable name marker for the single Companion profile |
| `EXTRA_INSTALLER_APP_CONFIG` | `app.tekit.installer.APP_CONFIG` | Intent extra carrying the installer appConfig to `SettingsActivity` |
| `ENGINEER_MODE_PACKAGE` | `com.sprd.engineermode` | Vendor engineering mode |
| `ENGINEER_MODE_ACTIVITY` | `com.sprd.engineermode.EngineerModeActivity` | Activity to open |
| `ACCESSIBILITY_COMPONENT` | `app.tekit/app.tekit.TekitAccessibilityService` | Accessibility settings entry and activation component |
| `RETIRED_ACCESSIBILITY_COMPONENTS` | `app.tekit/app.tekit.EngineerModeActivationService`, `app.tekit/app.tekit.focus.FocusAccessibilityService` | Accessibility list entries cleared by installation and device policy reconciliation |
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

One OEM component name is not in `Endpoints`: `com.iflytek.mdmadmin/.ui.LoginActivity` for the
local-admin entry opened by
[`TekitUiState`](../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt).

## Instance lock requests

The abstract socket `app.tekit.daemon`
([`DaemonLock`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt)) carries one-byte
requests. A connection with no byte is a probe. `0x41` asks the daemon to attach to the App again;
`0x48` asks it to request a hydrate conversion and is answered with one ack byte; `0x59` asks it to
yield.

The hydrate ack is `0x01` when a conversion is scheduled, `0x02` when the daemon is already
`HYDRATED` or `APP_READY`, or a conversion is running or pending, and `0x03` when it cannot accept
the request. The byte goes through `Hydration.requestHydrate`: in the internal probing phase the
request is kept pending; `NOT_HYDRATED` schedules the conversion; `APP_READY` and `HYDRATED` answer
already. Callers with Android app ID `1000` in any user may send all requests. The attached App's
full UID may send attach and hydrate.

## Boot network passthrough

The boot-network API client uses the private passthrough
([`BootNetworkRelay`](../app/src/main/kotlin/app/tekit/network/BootNetworkRelay.kt)): `POST` of a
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

The daemon attaches to the App; the App never binds the daemon.

Request: `ContentProvider.call(Endpoints.BRIDGE_METHOD_ATTACH, null, extras)` on authority
`app.tekit.bridge`, opened through `IActivityManager.getContentProviderExternal`.

| Extra key | Type | Meaning |
| --- | --- | --- |
| `daemon` | `IBinder` | The daemon's `IDaemonService` |
| `protocolVersion` | `int` | `Endpoints.PROTOCOL_VERSION` |
| `pid` | `int` | Daemon pid, must be positive |
| `uid` | `int` | Daemon uid, must equal `Binder.getCallingUid()` |

[`BridgeProvider`](../app/src/main/kotlin/app/tekit/BridgeProvider.kt) accepts callers with Android
app ID `1000` in any user for `attach` and requires all four extras (`SecurityException` otherwise).
A protocol mismatch or a non-positive pid is an `IllegalStateException`. It stores the daemon in
`DaemonRegistry` and replies with:

| Reply key | Type | Daemon | Meaning |
| --- | --- | --- | --- |
| `packageManager` | `IBinder` | required | `IPackageManager` from the App's `ActivityThread` |
| `packageInstaller` | `IBinder` | required | `IPackageInstaller` from that `IPackageManager` |
| `windowManager` | `IBinder` | required | `IWindowManager` from the App's `window` lookup |
| `activityTaskManager` | `IBinder` | optional | `IActivityTaskManager` from `activity_task`; absent on Android 9 |
| `usageStatsManager` | `IBinder` | required | `IUsageStatsManager` from the App's `usagestats` lookup |
| `nativeLibraryDir` | `String` | not read | Always empty; a 2.1.0 daemon rejects a reply without it and must attach to be restarted from the current APK |
| `primaryAbi` | `String` | not read | Always empty; same purpose as `nativeLibraryDir` |
| `appUid` | `int` | required, `>= 0` | App's uid; the daemon's only caller check |
| `packageName` | `String` | required | `app.tekit` |
| `sourceDir` | `String` | required | Installed APK path |
| `processSourceDir` | `String` | optional | APK path the App process was started from; differs from `sourceDir` when the process outlived a package replacement. App builds up to 2.2.0 do not send it, and a reply without it counts as a replaced process |
| `versionCode` | `int` | required | App version code |
| `versionName` | `String` | required | App version name |
| `signature` | `String` | required | Lower-case hex MD5 of the signer DER certificate |
| `md5` | `String` | required | Lower-case hex MD5 of the APK file |
| `size` | `long` | required | APK file size in bytes |
| `role` | `String` | required | This App process's `AppRole`: `MAIN` or `COMPANION` |
| `userId` | `int` | required | Android user of this App process |
| `notHydrated` | `Boolean` | Main only | The App's persisted hydration declaration. The daemon reads it for a Main reply (false when absent) and feeds it to `Hydration.onMainAttached`: `false` is `HYDRATED`, `true` is `APP_READY`. Companion replies carry no hydration declaration. |
| `protocolVersion` | `int` | not read | Same protocol version |
| `session` | `long` | not read | Per-App-process random id |

Main's reply waits up to 5 s (`BridgeProvider.ATTACH_STATE_WAIT_MS`) for the asynchronously
loaded App state. A timeout fails the attach, which the daemon retries; the reply never reports
the empty default state.

[`AppBridge`](../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt) turns a missing required key,
an `appUid < 0` or any malformed reply into `PROTOCOL`. A daemon method call is accepted only when
`Binder.getCallingUid()` equals the attached session's `appUid`; otherwise the reply is
`PERMISSION_DENIED`. The App links the daemon binder to death; a call or stream whose daemon binder
dies fails with `DISCONNECTED`, and a call with no daemon registered fails with `UNAVAILABLE`. A
re-attach makes the new session current; the previous attachment stays as a handoff fallback.
Both roles use the same AppSession and binders; `Main`-only RPCs and AIDL entries require
`AppRole.MAIN`, and Companion may call only `system.hello`, `system.status`, `system.hydration`
and `system.hydrateMain`.

In Main only, the provider accepts `call("actionKeyDehydrate", null, extras)` and
`call("actionKeyTeardown", null, extras)` from callers with app ID `1000`. The `daemon` extra must
match the daemon binder currently in `DaemonRegistry`. The call returns an empty bundle after
handing the request to `ProductRuntime`, which runs the operation asynchronously against the
requesting peer.
With the same caller and binder checks, `call("actionKeyCloseDock", null, extras)`
returns a boolean `dockClosed`: `true` when the App closes its resumed Dock or keeps a visible
split picker open, `false` when the daemon can open the Dock. The App handles the decision on its main
thread. Other provider methods and operations throw `UnsupportedOperationException`.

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
| 8 | `oneway void closeLiveFloat(IBinder owner, IDaemonCallback callback)` | Returns the original task to the primary display and releases the virtual display |
| 9 | `oneway void forwardLiveFloatTouch(IBinder owner, in MotionEvent event)` | Forwards touchscreen input to that session's virtual display |
| 10 | `oneway void openFloatingDisplay(String paramsJson, in Surface surface, IBinder owner, IDaemonCallback callback)` | Opens a task or launcher activity on its own virtual display and returns its task ID |
| 11 | `oneway void configureFloatingDisplay(IBinder owner, in @nullable Surface surface, int width, int height, int densityDpi, IDaemonCallback callback)` | Changes the target surface and viewport. A null surface detaches output |
| 12 | `oneway void dismissFloatingDisplay(IBinder owner, IDaemonCallback callback)` | Returns hosted tasks to the primary display in the background and releases the virtual display |
| 13 | `oneway void updateFloatingTapRegion(IBinder owner, IBinder windowSession, IBinder window, int left, int top, int width, int height)` | Updates the overlay's tap exclusion |
| 14 | `oneway void returnFloatingDisplayToBackground(IBinder owner, IDaemonCallback callback)` | Returns hosted tasks to the primary display in the background and releases the virtual display |

The standalone AIDL methods require `HYDRATED`. Methods with a callback answer `UNAVAILABLE`
in the other hydration states. The always-on-top methods require the Main App session and the
owner Binder identifies one display. `openFloatingDisplay` takes `LiveFloatOpen` and replies
with the Android task ID.
Configuration, close, and dismiss reply with `Unit`. The display operations with callbacks
acquire the exclusive lifecycle gate.

[`IDaemonCallback`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl) has one method:
`oneway void onFrame(String frame)`, delivered at most once per call or stream.

`openTaskSnapshot` is the only synchronous transaction: the descriptor travels in it, so the reply
is an encoded [`Frame`](../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt). The descriptor
carries the task snapshot as JPEG. The caller passes a one-element array (otherwise `BAD_REQUEST`)
and owns the descriptor it receives. A task without a snapshot is `NOT_FOUND`.

[`DaemonServer`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) handles `call`,
`callWithFile` and `callWithFiles` in this order: a call without a callback is dropped; the call
waits up to 20 s for the first session; a caller other than the session's `appUid` is
`PERMISSION_DENIED`; a blank method name or a missing descriptor is `BAD_REQUEST`; the hydration
gate ([Hydration lifecycle](#hydration-lifecycle)) is checked; an exclusive method takes the gate
([Method table](#method-table)); the hydration gate is checked again; then the params JSON is parsed
(`BAD_REQUEST` when unparsable) and the method is looked up (`UNKNOWN_METHOD` when absent). For a
file method the handler lookup comes before the parse. The three log streams only check the
callback, the caller uid and the descriptor; `openTaskSnapshot` checks the caller uid and its
one-element descriptor array.
[`DaemonClient`](../app/src/main/kotlin/app/tekit/DaemonClient.kt) waits 30 s for a reply
(`TIMEOUT` after that, `DISCONNECTED` when the binder dies) unless the caller passes a longer
deadline: install and update calls pass a deadline that covers their install timeout,
`mdm.appListPlan` and `mdm.appListApply` pass 60 s and 300 s, and `system.restart` passes
`Methods.RESTART_TIMEOUT_MS` (120 s, the daemon's handoff wait) plus 10 s. `openTaskSnapshot` has
its own 3 s timeout.

### File descriptor rules

- `callWithFile` carries one descriptor; `callWithFiles` carries at least one, and a `null` element
  makes the whole call `BAD_REQUEST`. `mdm.install` takes 1 to 64 files. `update.stage`,
  `update.install`, `mdm.appListPlan` and `mdm.appListApply` take exactly one.
- The App opens a read descriptor for `mdm.install`, `mdm.appListPlan`, `mdm.appListApply` and
  `update.install`. The daemon reads it and never writes into it.
- `update.stage` takes the reader of a reliable pipe. The App closes the writer after validating
  the complete archive and closes it with an error if decoding or volume selection fails.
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
`mayHaveExecuted`: an install claim survives an `INSTALL` failure whose request may have executed
or whose reply could not be decoded. A definite failure or failed initial row write drops the claim,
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
| `system.sprdStartup` | `Unit` | `SprdStartupStatus` | — | no |
| `system.policy` | `DevicePolicy` | `Unit` | — | yes |
| `system.policyV2` | `DevicePolicyUpdate` | `Unit` | — | yes |
| `system.hydration` | `Unit` | `HydrationStatus` | — | no |
| `system.hydrateMain` | `Unit` | `Unit` | — | yes |
| `system.dehydrate` | `DehydrateParams` | `DehydrateResult` | — | yes |
| `system.hydrateApps` | `HydrateAppsParams` | `HydrateAppsResult` | — | yes |
| `system.hydrateComplete` | `Unit` | `Unit` | — | yes |
| `system.hydrateApply` | `HydrateAppsParams` | `HydrateAppsResult` | — | yes |
| `system.startActivity` | `StartActivityParams` | `Unit` | — | yes |
| `system.reboot` | `Unit` | `Unit` | — | yes |
| `system.stop` | `Unit` | `Unit` | — | yes |
| `system.restart` | `Unit` | `Unit` | — | yes |
| `display.baseline` | `DisplayBaselineParams` | `DisplayBaseline` | — | no |
| `display.try` | `DisplayDensityParams` | `DisplayTrial` | — | yes |
| `display.confirm` | `Unit` | `Unit` | — | yes |
| `display.cancel` | `Unit` | `Unit` | — | yes |
| `display.recover` | `DisplayRecoveryPlan` | `DisplayRecoveryResult` | — | yes |
| `ifly.login` | `Unit` | `IflyLoginState` | — | no |
| `mdm.apps` | `Unit` | `MdmApps` | — | no |
| `mdm.rowWrite` | `MdmRow` | `Unit` | — | yes |
| `mdm.ownedWrite` | `OwnedRowWriteParams` | `Unit` | — | yes |
| `mdm.rowDelete` | `PackageParams` | `Unit` | — | yes |
| `mdm.install` | `MdmInstallParams` | `MdmInstalled` | `callWithFiles`, App→daemon | yes |
| `mdm.uninstall` | `PackageParams` | `Unit` | — | yes |
| `mdm.reconcile` | `MdmReconcileParams` | `MdmReconcileResult` | — | yes |
| `mdm.appListPlan` | `Unit` | `AppListPlan` | `callWithFile`, App→daemon | no |
| `mdm.appListApply` | `AppListApply` | `AppListSyncResult` | `callWithFile`, App→daemon | yes |
| `update.install` | `UpdateInstallParams` | `UpdateStatus` | `callWithFile`, App→daemon | yes |
| `update.stage` | `UpdateToken` | `StagedUpdate` | `callWithFile`, App→daemon | no |
| `update.commit` | `UpdateCommitParams` | `UpdateStatus` | — | yes |
| `update.cancel` | `UpdateToken` | `Unit` | — | no |
| `teardown` | `TeardownParams` | `TeardownResult` | — | yes |
| `teardown.execute` | `TeardownParams` | `TeardownResult` | — | yes |
| `tasks.recent` | `Unit` | `RecentTasks` | — | no |
| `tasks.start` | `TaskParams` | `Unit` | — | no |
| `tasks.remove` | `TaskParams` | `Unit` | — | no |
| `tasks.dockSplitStart` | `DockSplitStart` | `Unit` | Android 9 | yes |
| `tasks.dockSplitPick` | `DockSplitPick` | `Unit` | Android 9 | yes |
| `tasks.dockSplitCancel` | `TaskParams` | `Unit` | Android 9 | yes |
| `tasks.dockFollowFocus` | `DockPanePosition` | `Boolean` | Android 9 | yes |
| `tasks.dockFloatAvailability` | `Unit` | `FloatingAvailability?` | — | no |
| `tasks.dockFloatLaunchLayout` | `DockSplitApp` | `FloatingLaunchLayout` | Android 9 | no |
| `tasks.dockDisplayTasks` | `Unit` | `List<FloatingDisplayTask>` | Android 9 | no |
| `usage.foreground` | `ForegroundSwitchesParams` | `ForegroundSwitches` | — | no |

The param and result shapes are the serializers in
[`Models`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt). "Exclusive" is
[`MutatingMethods.requiresExclusive`](../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt).
A mutating method waits up to 5 s (`EXCLUSIVE_TIMEOUT_MS`) for a running exclusive operation and is
refused with `UNAVAILABLE` while another exclusive holds the instance or the instance is
starting/stopping. Read-only methods bypass the gate.

`tasks.dockFloatAvailability` reports Android 9 floating-window readiness from the forced
activity resize setting. `tasks.dockFloatLaunchLayout` reports the available task bounds and
declared Activity orientation for the initial window. `tasks.dockDisplayTasks` reports logical
app coordinates, projection rotation and physical buffer dimensions with the Activity resize metadata.

## Hydration lifecycle

[`HydrationState`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt) has three values and is
owned in memory by the daemon; it is not part of `DaemonState`, `HelloResult` or `app-state.json`.

| State | Meaning |
| --- | --- |
| `HYDRATED` | Main is visible and its attach reply declared `notHydrated=false`; hydration is complete. |
| `APP_READY` | Main is visible but hydration is not confirmed: the App reports `notHydrated=true` or has not completed, or Main has not attached yet. |
| `NOT_HYDRATED` | Main is hidden in user 0 (`isApplicationHidden(app.tekit, user 0)`). |

After startup the daemon is in an internal probing phase that reports `APP_READY`. Both AppBridges
keep trying to attach. Main's attach reply carries `notHydrated`: `false` makes the state
`HYDRATED`, `true` makes it `APP_READY`. Once Main has declared, later Companion probes are
ignored. If only Companion attaches first, the daemon reads
`isApplicationHidden(app.tekit, user 0)` through Companion's `IPackageManager` binder, retrying a
failed read every second: hidden is `NOT_HYDRATED`, visible is `APP_READY`. With neither bridge
connected the daemon stays probing and retries; there is no app-existence check and no `NOT_FOUND`
branch.

A hydrate request comes from `system.hydrateMain` (Companion role only), the instance lock byte
`0x48`, or three short Action Key presses in `NOT_HYDRATED`. `Hydration.requestHydrate` keeps it
pending while probing. In `NOT_HYDRATED` it schedules one exclusive conversion job (ack
`SCHEDULED` / `0x01`); in `APP_READY` or `HYDRATED` it answers `ALREADY` (`0x02`). One job
serializes the transitions, so repeated hydrate requests are idempotent and a request during
dehydrate stays pending until cleanup finishes.

The protocol shapes in
[`Models`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt) are:

| Shape | Fields |
| --- | --- |
| `HydrationStatus` | `state: HydrationState` |
| `LifecycleFailure` | `step: String`, `error: RpcError` |
| `DehydrateParams` | `apps: List<String>`, optional `fromActionKey: Boolean` (default `false`, omitted when false). `fromActionKey=true` requests a daemon Toast on entry; the method is accepted only in `HYDRATED`. The daemon resolves its own named managed Companion profile before dehydrate. |
| `HydrateAppsParams` | `apps: List<String>` |
| `DehydrateResult` / `HydrateAppsResult` | `failures: List<LifecycleFailure>` |

`apps` never contains `app.tekit`; the daemon handles tekit separately and rejects it in that list
with `BAD_REQUEST`. `system.hydration` is read-only and returns the current state. There is no
`system.hydrate` RPC. `system.hydrateMain` is Companion's only state-changing RPC: in
`NOT_HYDRATED` it schedules the conversion, in `APP_READY` it is an idempotent success, and in
`HYDRATED` it answers `UNAVAILABLE`.

The RPC gate accepts:

| State | Accepted methods |
| --- | --- |
| `HYDRATED` | The normal method table without the three hydrate methods and `system.hydrateMain` |
| `APP_READY` | `system.hello`, `system.status`, `system.hydration`, `system.stop`; `system.policy`, `system.policyV2`, `system.permissions`, `mdm.apps`, `mdm.ownedWrite`, `mdm.reconcile`, `display.cancel`, `tasks.recent`, `tasks.remove`; `system.hydrateApply`, `system.hydrateApps`, `system.hydrateComplete`, `system.hydrateMain` |
| `NOT_HYDRATED` | `system.hello`, `system.status`, `system.hydration`, `system.stop`; `system.dehydrate`, `system.hydrateMain` |

The independent AIDL entries are served only in `HYDRATED`.
`system.hydrateApply`, `system.hydrateApps` and `system.hydrateComplete` require an attached App and
`APP_READY`. Completion requires that Main pushed a policy during hydration. `system.hydrateApply`
checks that every target has a catalogue row before restoring package visibility, restores the
packages, and completes hydration in the same exclusive call; the two-step `system.hydrateApps`
then `system.hydrateComplete` contract serves a peer that uses it. Completion moves the state to
`HYDRATED` and resumes reconciliation with Main's policy. A failed `restoreTekit` conversion stays
`NOT_HYDRATED` and is retryable; there is no timeout rollback and no persisted phase. On Android 9, a successful
conversion that leaves Main unattached retries starting `HydrationActivity` in user 0 for five
seconds and then opens Companion with the touch prompt for another five; exhausting both windows
leaves the state `APP_READY`, without running dehydrate cleanup. Conversion and launch errors are
reported in `system.status`.

The daemon has no compiled version identity in its handshake. `--replace` on `DaemonMain` is the
explicit instruction to take the instance lock from a live holder: the installer uses
`DaemonMain --replace`, self-update/restart spawns `DaemonMain --replace`, and Companion's command
uses `DaemonMain --replace --jump-engineermode --open-companion`. Without `--replace`, a start
requests a reattach and leaves the holder in charge.

`system.dehydrate` is accepted only in `HYDRATED`. The App persists `notHydrated = true` before
sending its package plan. The daemon resolves its one named managed Companion profile before the
transition. `beginDehydrate()` moves the state from `HYDRATED` to `APP_READY`, cleanup runs at
`APP_READY`, and `finishDehydrate(mainHidden)` ends in `NOT_HYDRATED` when Main was hidden and in
`APP_READY` otherwise. A hydrate request during dehydrate is pending until cleanup finishes, and
starts the conversion when Main ends hidden. `fromActionKey` requests the daemon Toast on entry.
The reply acknowledges the transition even if cleanup reported failures; a failed Main hide leaves
Main visible in `APP_READY`, where the App's recovery runs.

`dehydrate` takes the App's package list and, in order: pauses reconciliation and clears the cached policy;
releases tekit's system associations (accessibility, always-on VPN/lockdown, VPN presentation and
confirm dialog, Assistant, DocumentsUI, persistent-app entries and a display trial) without
revoking permission or AppOps grants; hides the listed packages and then Main's `app.tekit` in
user 0 only; removes the helper policy rows of the listed packages and refreshes mdmservice;
deletes their `APP_INFO` catalogue rows, Main's own self row included, and refreshes mdmservice.
The install whitelist follows the hidden set: the entries of the hidden packages, Main included,
are removed. A package whose hide fails keeps its row and its whitelist entry, and rows of packages
that stayed visible remain in the provider. The daemon stays alive with reconciliation paused. Its Companion bridge is attached
independently of Main's bridge, so Companion sees the state both before and after dehydrate.

The daemon keeps the package binder from the current App attachment, including Companion's, so a
hydrate request can refresh MDM and unhide Main in user 0. A request accepted in `NOT_HYDRATED`
runs one exclusive conversion job (`Hydration.runHydrate` / `restoreTekit`): creates tekit's self
MDM row from the installed APK metadata (the bootstrap row values; an attached App session supplies
the version, signer, md5 and size, otherwise the installed package and APK are read), adds its
install-whitelist entry, refreshes MDM, starts the Network Kill Loop
(the system private DNS hostname `127.0.0.1` in hostname mode and
`IActivityManager.killUid` on mdmservice's uid, with a 100 ms delay between iterations), unhides
Main, reconciles the VPN settings synchronously, stops the loop and returns private DNS to
`opportunistic` with no manual hostname, publishes `APP_READY` and requests a bridge reattach to
wake Main in the background. A newer App session replaces the retained binder. A `restoreTekit`
failure leaves the state `NOT_HYDRATED` and retryable; the conversion records no persistent phase
and has no timeout rollback. Continuing from `APP_READY` does not rerun the kill loop, unhide or
VPN ensure.

The App's observer (`ProductRuntime.observeHydration`) treats `APP_READY` as the hydration
request: it pushes its policy, restores its owned MDM rows from its own state and the installed
packages (an owned-row write also adds its packages to the install whitelist), and sends
`system.hydrateApply` to that daemon. The daemon checks that all target rows
exist before restoring package visibility and completes hydration under the same exclusive lease
when the plan has no failures. Device policy reconciliation resumes with Main's policy. When the daemon rejects
`system.hydrateApply` with `UNKNOWN_METHOD`, or with the `UNAVAILABLE` message of its `HYDRATING`
gate (`canUseLegacyHydrateHandshake`), the App checks the catalogue and uses
`system.hydrateApps` followed by `system.hydrateComplete` on the same peer. App state supplies the
policy, owned rows and package list.

`app-state.json.notHydrated` is the App's persisted hydration holder. While it is true, Main
Activities finish without displaying product content and `ProductRuntime` observes
`system.hydration`; normal handshake, automatic activation, VPN, Dock, install, and log collection
are suspended, and it publishes no VPN configuration (`null`) until the flag clears. A failed
hydration or handshake leaves the flag true. The App clears it after a successful completion reply
or a `HYDRATED` observation from the daemon that received its completion request
(`hydrateCompletionPeer`). After saving the cleared flag, Main requests Dock through
`system.startActivity` on that daemon. `unconfirmedDehydrate` tracks a `system.dehydrate` this App
process sent to a daemon whose result is uncertain (for example `mayHaveExecuted`). A
`HYDRATED` observation from that same daemon clears the flag after `HYDRATION_SETTLE_MS` (6 s). A
`NOT_HYDRATED` observation clears the completion peer and the unconfirmed request. A dehydrate
call that is definitely rejected while the daemon still reports `HYDRATED` clears the flag at
once. Loading `notHydrated = true` from disk at process start does not create an unconfirmed
request. A `HYDRATED` observation from a different daemon does not clear the flag.

At the end of its normal handshake the App reads `system.hydration`: `HYDRATED` is usable,
`APP_READY` returns a retriable message and the App retries the handshake without publishing the
full connected state, and `NOT_HYDRATED` reports “tekit 已暂停”. The handshake does not call
`system.hydrateComplete`; Main's attach reply carries the declaration.

When no daemon exists, Companion copies one activation command to the shared clipboard and opens
the engineering mode in its managed profile. The managed-profile page process has uid 101000 and
app ID 1000. Pasting the command there runs `DaemonMain --replace --jump-engineermode --open-companion`,
which opens `com.sprd.engineermode/.EngineerModeActivity` in user 0 through
`IActivityManager.startActivityAsUser` and exits 0 before runtime setup. A failed jump exits 1.
The clipboard is shared with related profiles unless a cross-profile
clipboard restriction is set. The user pastes the same command into the main-user engineering
mode; that process has uid 1000, ignores `--jump-engineermode`, takes the instance with
`--replace` and starts the daemon. `--open-companion` opens Companion in its managed profile once
the instance is serving and the bridges have started. The Activity shows the hydration action only
in `NOT_HYDRATED`, where pressing it calls `system.hydrateMain`. Main attaches on its separate bridge and
declares its `notHydrated` in the attach reply. See
[Companion activation command](#companion-activation-command).

The catalogue and the package are separate interfaces: `mdm.rowWrite`, `mdm.ownedWrite` and
`mdm.rowDelete` change only `APP_INFO` (`mdm.ownedWrite` is the App's already-disguised owner path
and also adds the written packages to the install whitelist), `mdm.apps` reads it with the
installed versions, `mdm.install` installs only a package whose row already exists with the same
version, and `mdm.uninstall` uninstalls the package and removes its install-whitelist entry. A
system-app uninstall leaves the row in place; a managed uninstall calls `mdm.uninstall` and then
`mdm.rowDelete`. `mdm.appListPlan` only reads the catalogue and computes the plan;
`mdm.appListApply` writes and deletes only the selected rows. Neither installs nor uninstalls a
package.

`AppListPayload` carries `dataList` and `keepPackages`. The App filters out blocked system apps
from `dataList` and sends `managedApps + mdmScope + installClaims + blockedSystemApps` package names
as the keep set. `keepPackages` rows and `app.tekit` are outside the plan. Every other catalogue row
absent from `dataList` is a deletion candidate. `mdm.appListApply` deletes the selected candidates.
`mdm.reconcile` applies its own narrower scope rule for the startup cleanup.

Continuous logging uses the AIDL streams; there is no JSON-RPC log method.

`system.policyV2` and `system.policy` apply idempotent desired state. The mutating one-shot methods are ops:
`teardown.execute`, install/update, display changes and stop/restart. The App sends an op with a
live daemon session and keeps no local op queue. Without a daemon the App offers a partial manual
uninstall through the system uninstaller. See [Teardown](architecture.md#teardown).

`TeardownParams` carries `steps`, `managedApps`, `mdmPackages`, and optional `fromActionKey`
(default `false`, omitted when false). With `fromActionKey: true`, the daemon requires `HYDRATED`
and requests a Toast before executing the plan.

`DevicePolicy` is `{usbDebugging, allowDocumentsUi, allowBluetooth, vpnEnabled, alwaysRunApps}`.
`vpnEnabled` is a compatibility field. The App sends `true`, and the daemon applies the VPN gates
independently of the field. `DevicePolicyUpdate` carries `{policy, autoStopOemComponents, managedApps}`
through `system.policyV2`. `managedApps` is Main's complete package scope for persistent-app
membership. Within that scope, `policy.alwaysRunApps` selects the entries to keep. The optional
field is omitted for a peer that accepts V2 without a managed scope. A peer that supports base
policy receives the nested `DevicePolicy` through `system.policy`. Requests without a managed
scope use the packages named by the base policy during this daemon's hydrated session.
Both methods are accepted in `HYDRATED` and `APP_READY`.
In `APP_READY` they stage the policy for reconciliation at hydration completion.
`PermissionSnapshot` is the four gates `accessibility`, `vpnAppOp`, `alwaysOnVpn` and `lockdown`.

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
object of [the state file](#state-file-app-statejson-version-6)). Unknown fields and malformed JSON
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
are 404 and other methods 405.
[`BootNetworkRelay`](../app/src/main/kotlin/app/tekit/network/BootNetworkRelay.kt) uses the boot
network when the TLS connection pinned to the compiled `iflytek.pem` certificate returns HTTP 200
and the body matches the three fields.

## State file: `app-state.json` version 6

[`AppState`](../app/src/main/kotlin/app/tekit/state/AppState.kt) is the App-owned product state
record. It lives at device-protected `files/app-state.json` (storage is resolved through
`createDeviceProtectedStorageContext()`) and only the App's main process
(`Application.getProcessName() == packageName`) reads or writes it. User files such as the mihomo
profile and the log buffer are separate.

The default record:

```json
{
  "version": 6,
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
    "allowActionKeyUninstall": false,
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
  "notHydrated": false,
  "managedApps": [],
  "mdmScope": [],
  "installClaims": [],
  "mdmDisguises": {},
  "mdmDisguisePending": [],
  "blockedSystemApps": [],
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
| `version` | `Int` | `6` | `AppStateCodec.CURRENT_VERSION` |
| `config.blockTelemetry` | `Boolean` | `true` | App-side |
| `config.useLocalPolicy` | `Boolean` | `true` | App-side |
| `config.localPolicy.{teaManage,userStrategy,devStrategy,wobSite,appSite}` | `Boolean` | `true` | App-side local-policy routes |
| `config.usbDebugging` | `Boolean` | `false` | `DevicePolicy` |
| `config.allowDocumentsUi` | `Boolean` | `false` | `DevicePolicy` |
| `config.allowBluetooth` | `Boolean` | `false` | `DevicePolicy` |
| `config.autoStopOemComponents` | `Boolean` | `true` | OEM launcher and login cleanup |
| `config.alwaysRunApps` | `List<String>` | `[]` | `DevicePolicy` |
| `config.autoActivation` | `Boolean` | `true` | App-side |
| `config.allowActionKeyUninstall` | `Boolean` | `false` | Allows Action Key teardown |
| `config.findProcess` | `Boolean` | `false` | App-side |
| `config.logCollect.enabled` | `Boolean` | `false` | Log collection on |
| `config.logCollect.bootTrigger` | `Boolean` | `false` | Boot trigger on |
| `config.logCollect.keywords` | `List<String>` | `[]` | Keyword triggers |
| `config.logCollect.presets` | `List<String>` | `[]` | Preset triggers |
| `config.logCollect.windows` | `Map<String, {before: Int?, after: Int}>` | `{}` | Lines kept per trigger |
| `config.logCollect.bufferMegabytes` | `Int` | `64` | Log buffer size |
| `notHydrated` | `Boolean` | `false` | Main is suspended pending hydration; written before `system.dehydrate` |
| `managedApps` | `List<String>` | `[]` | Managed packages |
| `mdmScope` | `List<String>` | `[]` | Packages in the MDM scope |
| `installClaims` | `List<{packageName: String, versionCode: Int, claimedAt: Long}>` | `[]` | Installs whose result is unknown |
| `mdmDisguises` | `Map<String, {targetPackage: String, name: String, iconUrl: String?}>` | `{}` | Stable disguise targeting for tekit-owned rows |
| `mdmDisguisePending` | `List<String>` | `[]` | Owned packages whose disguise still has to be written |
| `blockedSystemApps` | `List<String>` | `[]` | Package names excluded from the system-app store |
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
- `AppConfig.toDevicePolicyUpdate()` supplies `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`,
  `alwaysRunApps`, and `autoStopOemComponents` to the daemon. Telemetry, local policy,
  auto-activation, process lookup and log collection stay in the App. A fresh install's `config` comes from the
  [installer appConfig](#installer-appconfig).
- `notHydrated` is the App's persisted hydration holder, written true before it sends
  `system.dehydrate`. The App clears it when the daemon confirms recovery (a successful completion
  reply or a `HYDRATED` observation from the completing peer), when a definite dehydrate rejection
  leaves the daemon `HYDRATED`, or when a stable `HYDRATED` observation from the same daemon
  settles its own unconfirmed dehydrate request (`HYDRATION_SETTLE_MS`, 6 s).
- `installClaims` record an install whose result is unknown. A claim whose package reaches the
  target version is settled at once; one whose package is absent or below the target is settled
  after 10 minutes (`InstallClaimSettlement.CLAIM_TTL_MS`); an unknown PackageManager query keeps
  the claim.
- `update.phase` is the `UpdatePhase` enum name (`IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`,
  `FAILED`). It is the crash-recovery record for self update.
- `display` is the App-persisted density record. The App writes the trial before calling
  `display.try` and clears it on confirm or cancellation. For recovery the App sends
  `DisplayRecoveryPlan` with positive `trialDensity` and optional positive `restoreDensity` from
  the record. `display.recover` checks the live trial and current WindowManager density under the
  trial lock. The daemon uses its own captured density to roll back a matching live trial while
  its preview is in effect. Without a live trial it uses `restoreDensity` if the current density
  equals `trialDensity`. A different
  live trial returns `UNAVAILABLE`; a read or restore failure keeps the App's record for a retry.
  `DisplayRecoveryResult` reports the settled `density` and whether the daemon changed it
  (`restored`). The daemon owns the ten-second timer and the exit-hook rollback.
- `blockedSystemApps` is the App-owned desired blocklist. Addition persists the intent ahead of
  catalogue removal and uninstall. Removal releases the exclusion for catalogue sync.

[`AppStateCodec`](../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt) decodes strictly:
malformed JSON, unknown fields, a missing or non-integer version, a version newer than 6, or a
version with no upgrade step are errors; absent fields take their defaults. The upgrades are
version 1 → 2 (which drops `logCollect.postTriggerSeconds` and `logCollect.retentionDays`),
version 2 → 3 (which adds the empty disguise maps; the App selects their first entries) and
version 3 → 4 (which adds `notHydrated = false`), version 4 → 5 (which removes `vpnWanted`),
and version 5 → 6 (which initializes the system-app blocklist empty).
[`AppStateStore`](../app/src/main/kotlin/app/tekit/state/AppStateStore.kt) copies the original to
`files/backup/app-state.json.v<old>` before atomically replacing the active record with the
upgraded state. An unreadable record moves to `files/backup/app-state.json.corrupt-<epochMs>`, and the App
logs the backup name and envelope version under `TekitState` before loading defaults. Backup names
use a `-<n>` suffix on collision. Writes use a sibling temporary file, `fsync`, then an atomic
rename. The store serializes reads, writes and `update {}` with one lock, and `ProductRuntime`
publishes an immutable snapshot after each write.

Daemon statelessness: the daemon never reads `app-state.json`; it keeps only derived in-memory data
needed to execute RPCs and bring tekit up before the App attaches. The ownership principle and the
coarse-to-fine bring-up order are in
[architecture.md](architecture.md#state-ownership-and-bring-up-order); the daemon's in-memory state
and the in-memory hydration state are described in
[architecture.md](architecture.md#app-state-and-daemon-statelessness).

## Chromium site usage

The optional Android content provider at `content://app.tekit.siteusage` accepts
`ContentResolver.call(uri, "recordV1", null, extras)` from `org.chromium.chrome`
in the Main App's Android user. The caller UID must belong solely to that package.
Tekit accepts reports while the product is active.

| Extra | Type | Value |
| --- | --- | --- |
| `host` | String | Canonical lowercase ASCII hostname for an HTTP or HTTPS page |
| `start_ms` | Long | Interval start in Unix epoch milliseconds |
| `end_ms` | Long | Interval end in Unix epoch milliseconds, exclusive |
| `icon_png` | Byte array, optional | Cached PNG favicon, at most 64 × 64 pixels and 24 KiB |

Report completed, recent visible-tab intervals of at most two minutes. Regular tabs are
eligible. The response contains the boolean `accepted`. The provider supplies no history
or app usage through this interface. The dashboard applies the attribution described in
[Digital Wellbeing](architecture.md#digital-wellbeing).

## Daemon identity

The daemon has no separate version code or name. `Endpoints.PROTOCOL_VERSION` is the wire
compatibility identifier for both peers; replacement is driven only by the explicit `--replace`
flag from the installer, self-update/restart, and Companion's engineering-mode command. App
`versionCode` and `versionName` live only in `app/build.gradle.kts` and remain update metadata.
`DaemonMain` runs only as app ID 1000 in user 0; an app-ID-1000 process in another user with
`--jump-engineermode` opens user 0's engineering mode and exits before taking the lock or building
a runtime, and every other uid exits 1.

## Companion activation command

When no daemon is running, Companion copies one command to the primary clip:

```text
/system/bin/app_process -cp <apk> /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace --jump-engineermode --open-companion
```

`CompanionCommand.command(sourceDir)` is the thin wrapper over
`DaemonCommand.companion(sourceDir)`. Companion opens the vendor engineering mode in its own
Managed Profile. The user pastes the command there; the uid-101000 (app ID 1000) process sees
`--jump-engineermode`, opens `com.sprd.engineermode/.EngineerModeActivity` in user 0 through
`IActivityManager.startActivityAsUser` and exits 0 without taking the instance lock, creating a
bridge or changing state; a failed start logs and exits 1. The clipboard is shared across related
profiles unless a cross-profile clipboard restriction is set. The user pastes the same command in
the main-user engineering mode; that uid-1000 process ignores `--jump-engineermode` and takes the
instance from a live holder with `--replace`, then opens Companion in its managed profile with
`--open-companion` once the daemon starts serving. The page splits the command on whitespace and
execs the argv without a shell, so the APK path must contain no whitespace. The App's activation without
a daemon is `DaemonCommand.main(sourceDir)` with no option; the installer's replacement command is
the same `app_process` line with `--replace`.
