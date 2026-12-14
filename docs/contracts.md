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
| `USER_ID` | `0` | Every provider, package and task call |
| `SYSTEM_UID` | `1000` | Daemon UID and bridge caller check |
| `SHELL_UID` | `2000` | Bootstrap uid |
| `BRIDGE_AUTHORITY` | `app.tekit.bridge` | App's exported ContentProvider |
| `BRIDGE_METHOD_ATTACH` | `attach` | The provider's only method |
| `INSTANCE_LOCK_NAME` | `app.tekit.daemon` | Abstract socket of the single-instance lock |
| `DAEMON_NICE_NAME` | `tekit-daemon` | `app_process --nice-name`, cgroup name, logcat tag |
| `BOOTSTRAP_NICE_NAME` | `tekit-adb` | `app_process --nice-name`, logcat tag |
| `EXTRA_INSTALLER_APP_CONFIG` | `app.tekit.installer.APP_CONFIG` | Intent extra carrying the installer appConfig to `MainActivity` |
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
| `SELF_APP_ID` | `1922656` | tekit's own `APP_INFO.APP_ID` |
| `SELF_DOWNLOAD_PREFIX` | `https://api.changyan.com/tekit/apk/` | Self row download URL prefix |
| `NETWORK_STATUS_URL` | `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` | Boot network probe |
| `NETWORK_PASSTHROUGH_URL` | `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough` | Boot-network V7 relay |

The App also depends on these OEM component names that are not in `Endpoints`:
`com.iflytek.mdmservice.receiver.MdmRefeshServiceData` /
`com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA` for the catalogue refresh broadcast, and
`com.iflytek.mdmadmin/.ui.LoginActivity` for the local-admin entry
([`MdmCatalog`](../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt),
[`TekitUiState`](../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt)).

The boot-network API client uses the private passthrough
([`BootNetworkRelay`](../app/src/main/kotlin/app/tekit/BootNetworkRelay.kt)). The frame is a
[`BootPassthroughRequest`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt)
`{method, url, headers, bodyBase64}` and the reply is
`{status, headers, bodyBase64}`; the boot host only relays `https://api.changyan.com`, caps the
request at 8 MiB and the origin body at 16 MiB, and uses the same pinned certificate as the status
probe. The public `queryApplicationByConditionV7` route remains 403 for every other client.

## Bridge attach

The daemon attaches to the App; the App never binds the daemon.

Request: `ContentProvider.call(Endpoints.BRIDGE_METHOD_ATTACH, null, extras)` on authority
`app.tekit.bridge`.

| Extra key | Type | Meaning |
| --- | --- | --- |
| `daemon` | `IBinder` | The daemon's `IDaemonService` |
| `protocolVersion` | `int` | `Endpoints.PROTOCOL_VERSION` |
| `pid` | `int` | Daemon pid, must be positive |
| `uid` | `int` | Daemon uid, must equal `Binder.getCallingUid()` |

`BridgeProvider` accepts only caller uid `1000`, requires all four extras, and rejects a protocol
mismatch. It stores the daemon in `DaemonRegistry` and replies with:

| Reply key | Type | Meaning |
| --- | --- | --- |
| `packageManager` | `IBinder` | `IPackageManager` from the App's `ActivityThread` |
| `packageInstaller` | `IBinder` | `IPackageInstaller` from that `IPackageManager` |
| `windowManager` | `IBinder` | `IWindowManager` from the App's `window` lookup |
| `activityTaskManager` | `IBinder`? | `IActivityTaskManager` from `activity_task` on Android 10+; absent on 9 |
| `usageStatsManager` | `IBinder` | `IUsageStatsManager` from the App's `usagestats` lookup |
| `nativeLibraryDir` | `String` | Always empty; required by a 2.1.0 daemon to attach before its restart |
| `primaryAbi` | `String` | Always empty; same purpose as `nativeLibraryDir` |
| `appUid` | `int` | App's uid; the daemon's only caller check |
| `packageName` | `String` | `app.tekit` |
| `sourceDir` | `String` | Installed APK path |
| `processSourceDir` | `String`? | APK path the App process was started from; differs from `sourceDir` when the process outlived a package replacement. Absent from builds up to 2.2.0 |
| `versionCode` | `int` | App version code |
| `versionName` | `String` | App version name |
| `signature` | `String` | Lower-case hex MD5 of the signer DER certificate |
| `md5` | `String` | Lower-case hex MD5 of the APK file |
| `size` | `long` | APK file size in bytes |
| `protocolVersion` | `int` | Same protocol version |
| `session` | `long` | Per-App-process random id |

The daemon validates every reply key; a missing required key or an `appUid < 0` is `PROTOCOL`. A daemon
method call is accepted only when `Binder.getCallingUid()` equals the attached session's `appUid`.
The App links the daemon binder to death; a dead daemon becomes `DISCONNECTED`, and a re-attach
replaces the session.

## AIDL

[`IDaemonService`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl) is declared in this
order, which is the transaction order. New methods go at the end only.

| Transaction | Method |
| --- | --- |
| 1 | `oneway call(String method, String paramsJson, IDaemonCallback callback)` |
| 2 | `oneway callWithFile(String method, String paramsJson, in ParcelFileDescriptor file, IDaemonCallback callback)` |
| 3 | `oneway callWithFiles(String method, String paramsJson, in ParcelFileDescriptor[] files, IDaemonCallback callback)` |
| 4 | `String openTaskSnapshot(int taskId, out ParcelFileDescriptor[] snapshot)` |
| 5 | `oneway startLogStream(in ParcelFileDescriptor sink, IDaemonCallback callback)` |
| 6 | `oneway startDmesgStream(in ParcelFileDescriptor sink, IDaemonCallback callback)` |
| 7 | `oneway startLogcatDump(in ParcelFileDescriptor sink, IDaemonCallback callback)` |

[`IDaemonCallback`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl) has one method:
`oneway onFrame(String frame)`, delivered at most once.

`openTaskSnapshot` is the only synchronous transaction: the descriptor travels in it, so the reply
is an encoded [`Frame`](../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt). The caller passes
a one-element array and owns the descriptor it receives. A task without a snapshot is `NOT_FOUND`.

### File descriptor rules

- `callWithFile` requires exactly one descriptor; `callWithFiles` requires at least one (up to 64
  for `mdm.install`).
- The App opens a read descriptor for `mdm.install`, `mdm.appListPlan`, `mdm.appListApply` and
  `update.install`. The daemon reads it and never writes into it.
- `DaemonClient` closes the App's descriptor after the binder call in every outcome. The daemon
  closes its received descriptor in `DaemonServer.submit` after the handler and before the reply.
  Handlers that read a descriptor use a duplicate, so the server's close is the only close of the
  original.
- A log stream sink is the exception: once `startLogStream`/`startDmesgStream`/
  `startLogcatDump` accepts it, the
  stream owns it and closes it exactly once. `DaemonServer` closes it only when the request is
  rejected (no callback, wrong uid, null sink). The App closes its read end, which ends the stream.

## Frames

```json
{"type":"response","id":0,"result":null}
{"type":"failure","id":0,"error":{"code":"unavailable","message":"..."}}
```

`type` is the only discriminator. `WireJson` uses `encodeDefaults = true`, `explicitNulls = true`,
`ignoreUnknownKeys = false`, `isLenient = false`. Unknown fields, missing required fields and
unknown enum values are rejected. `id` is currently always `0` from the daemon; it is reserved for
correlating a call. The daemon converts a handler failure to a frame exactly once in `Handlers`:
an `RpcException` keeps its code, anything else becomes `INTERNAL` after `onUnexpected` records the
stack.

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
`mayHaveExecuted`, not the message text: an install claim survives a failure whose request may have
executed, and is dropped for a definite failure.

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

"Exclusive" is [`MutatingMethods.requiresExclusive`](../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt).
A mutating method waits up to 5 s for a running exclusive operation and is refused with
`UNAVAILABLE` while another exclusive holds the instance or the instance is starting/stopping.
Read-only methods bypass the gate.

The catalogue and the package are separate interfaces: `mdm.rowWrite` and `mdm.rowDelete` change only
`APP_INFO`, `mdm.apps` reads it with the installed versions, `mdm.install` installs only a package
whose row already exists with the same version, and `mdm.uninstall` uninstalls only the package. A
system-app uninstall leaves the row in place; a managed uninstall calls `mdm.uninstall` and then
`mdm.rowDelete`. `mdm.appListPlan`/`mdm.appListApply` write and delete rows in a reviewed batch and
never install or uninstall a package.

`AppListPayload` carries `dataList` and `keepPackages`; the App sends
`managedApps + mdmScope + installClaims` as the keep set. Every catalogue row absent from `dataList`,
not in `keepPackages` and not `app.tekit` is a deletion candidate; `mdm.appListApply` deletes only
the selected ones. `mdm.reconcile` keeps its narrower scope rule for the startup cleanup.

Continuous logging uses the AIDL streams; there is no JSON-RPC log method.

`system.policy` is the idempotent desired state. The mutating one-shot methods are ops: `vpn.restore`,
`teardown`, install/update, display changes and stop/restart. The App sends an op only with a live
daemon session and keeps no local op queue. `teardown` is the one exception: without a daemon the App
offers a partial manual uninstall that can only drive the system uninstaller and leaves system
settings behind.

`DevicePolicy.vpnEnabled` is the App's master intent; the daemon never changes it. While it is
`false`, the three VPN ensurers return without writing. The one-shot cleanup is the separate
`vpn.restore` op: it returns the failed items, and the App stops its VPN only when that list is empty.
`VpnRestoreResult` is `{failures: [{step, error}]}` with step `ALWAYS_ON`, `APP_OPS` or
`CONFIRM_DIALOG`. `PermissionSnapshot` stays the four gates: `accessibility`, `vpnAppOp`,
`alwaysOnVpn` and `lockdown`.

## Installer appConfig

The host installer config's `appConfig` member is opaque JSON. The installer copies its exact
source text to a temporary file and pushes it to
`/data/local/tmp/tekit-installer-app-config.json`; the bootstrap helper reads those bytes,
Base64-encodes them without line wrapping and starts the App with
`am start -W -n app.tekit/.MainActivity --es app.tekit.installer.APP_CONFIG <base64>`. A missing,
unreadable or larger-than-64 KiB file fails the bootstrap.

[`MainActivity`](../app/src/main/kotlin/app/tekit/MainActivity.kt) passes the extra to
`ProductRuntime.applyInstallerConfig`, which decodes standard Base64 and then a strict
[`AppConfig`](../app/src/main/kotlin/app/tekit/state/AppState.kt) JSON document. Unknown fields and
malformed JSON are errors. The decoded config is applied only when `app-state.json` did not exist
when the App process started, and at most once per process; an existing record is never overwritten.
A payload that fails to decode is logged and ignored. The installer and the helper never decode the
payload, so the App is its only validator.

## Boot network status

The device proves it reaches the boot host over TLS with the rewriter certificate pinned:

```text
GET https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status
200 application/json;charset=utf-8
{"network":"tekit","role":"boot","version":1}
```

`boot/rewriter` serves it on `listen.privatePort` (default `44752`); the device-side
[`BootNetworkProbe`](../app/src/main/kotlin/app/tekit/BootNetworkProbe.kt) trusts only the combined
`iflytek.pem` certificate. A different certificate, a non-200 answer or an unreadable body is not a
connected boot network.

## State file: `app-state.json` version 2

[`AppState`](../app/src/main/kotlin/app/tekit/state/AppState.kt) is the App-owned product state
record. It lives at device-protected `files/app-state.json` (storage is resolved through
`createDeviceProtectedStorageContext()`) and only the App's main process
(`Application.getProcessName() == packageName`) reads or writes it. User files such as the mihomo
profile and the log buffer are separate.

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
      "windows": {"BOOT": {"before": 1000, "after": 500}, "KEYWORD:text": {"before": null, "after": 500}},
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

- `version` is `2` (`AppStateCodec.CURRENT_VERSION`). A version 1 record is backed up and upgraded:
  `logCollect.postTriggerSeconds` and `logCollect.retentionDays` are dropped. The installer appConfig
  accepts and ignores these two fields.
- `logCollect.windows` maps a trigger (`BOOT`, `MANUAL`, `KEYWORD:<keyword>`, `PRESET:<preset>`) to the
  logcat lines kept before and after it; `before: null` is the whole system buffer and an absent
  trigger uses 1000 and 500. `logCollect.bufferMegabytes` is the size of the log buffer.
- `logFilter` is the filter of the log page; empty `levels` or `keywords` do not filter.
- `vpnWanted` is the App's VPN master intent. `AppConfig.toDevicePolicy(vpnEnabled)` is the only
  value the daemon receives; it carries `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`,
  `vpnEnabled` and `alwaysRunApps`. Telemetry, local policy, auto-activation, process lookup and log
  collection stay in the App. A fresh install's `config` comes from the installer appConfig; absent
  `AppConfig` fields keep their defaults and an existing record is not touched.
- `installClaims` entries are `{packageName, versionCode, claimedAt}`. They record an install whose
  result is unknown; the claim TTL is 10 minutes.
- `update.phase` is the `UpdatePhase` enum name (`IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`,
  `FAILED`). It is the crash-recovery record for self update.
- `display` is the App-persisted density record: `baseDensity` (panel baseline), `targetDensity`
  and an optional `trial {density, startedAt}`. The App writes the trial before calling
  `display.try`, clears it on confirm/cancel, and on start/attach restores a surviving trial through
  the daemon (cancel, then set the recorded base and confirm). The daemon still owns the ten-second
  timer and the exit-hook rollback; the persisted record is the recovery evidence if the daemon was
  killed.
- `appListBlocklist` is the App-owned blocklist of the application-list review. `ProductRuntime.updateAppListBlocklist`
  writes it; the review starts every change of a blocklisted package unselected and moves it to the
  end. It does not enter `keepPackages` and does not change the catalogue directly.

Strict decoding: unknown fields, a missing/invalid version, a version newer than 2, or a version
with no upgrade step are errors. On such a record the store renames it to
`files/backup/app-state.json.corrupt-<epochMs>` and starts from defaults. Writes use a sibling
`app-state.json.tmp`, `fsync`, then an atomic rename. The store serializes reads, writes and
`update {}` with one lock, and `ProductRuntime` publishes an immutable snapshot after each write.

Daemon statelessness: the daemon never reads `app-state.json`. Its runtime state is only the
attached `AppSession` (including the two package binders), the last `DevicePolicy` in `EnsureEngine`,
the `selfRegistered`/`cgroupDetached`/`displayBaseline` flags, the display trial timer, open log
streams and the update restart schedule. A daemon restart loses all of it; the App re-attaches,
pushes policy and reconciles.

## Version identity

[`DaemonVersion`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonVersion.kt) reports the version
compiled into the APK the daemon was started from, not the attached App's version.

| Constant | Source | Current |
| --- | --- | --- |
| `PROTOCOL_VERSION` | `Endpoints` | `1` |
| App `versionCode` / `versionName` | `app/build.gradle.kts` | `105` / `2.5.0` |
| Daemon `VERSION_CODE` / `VERSION_NAME` | `daemon/build.gradle.kts` | `105` / `2.5.0` |

A release bumps the two App fields and the two daemon fields together.
[`DaemonVersionCheck`](../app/src/main/kotlin/app/tekit/DaemonVersionCheck.kt) compares
`HelloResult.daemonVersionCode` with the App's code: older permits one `system.restart`, newer is
reported and never restarted, equal runs the handshake steps.
