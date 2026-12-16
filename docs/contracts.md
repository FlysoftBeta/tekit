# tekit contracts

The wire and state contracts shared by the App, `tekit-daemon`, `tekit-adb` and the bootstrap
profile helper. They are checked against
[`protocol`](../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt),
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
| `BRIDGE_METHOD_RESOLVE_OWNER` | `resolveOwner` | Connection owner query |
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
| `MANAGED_PROFILE_USER_KEY` | `tekit_managed_profile_user` | `Settings.Global` managed profile marker; the bootstrap profile helper writes it and the Companion reads it as the automatic daemon target |
| `AUTO_ACTIVATION_SUPPRESSION_KEY` | `tekit_auto_activation_suppressed_boot` | `Settings.Global` boot count written by `system.stop`; suppresses Companion automatic activation for that boot |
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
user, supplied at startup as `DaemonMain boot <userId>` or `DaemonMain daemon <userId>`; both
arguments are required, and a missing argument, unknown mode or invalid user id exits 1. A daemon
targeting the main user owns one App bridge: it opens the App provider in the target user and
expects that user's App in the reply. A daemon targeting another user owns two bridges: the primary
bridge opens the target user's provider and expects that user's App, and the companion bridge opens
the main-user provider and expects the main-user App. The primary session belongs to the target
user; the companion session belongs to the main user. Each bridge validates the reply's user against
its expected App user, and the daemon has no companion bridge when its target is the main user. The
App derives its own user with `Process.myUid() / Endpoints.USER_ID_RANGE` and returns it in the
reply.

The provider exposes three methods; every one of them requires caller uid `1000`. `attach`
establishes or replaces the daemon session. `profileOwner` and `resolveOwner` are queries and do not
attach or replace that session.

| Provider method | Extras | Reply |
| --- | --- | --- |
| `attach` | `daemon`, `protocolVersion`, `pid`, `uid` | The attach reply described below |
| `profileOwner` | `userId` | `ownerKnown`, `owner` ([Bridge profile owner query](#bridge-profile-owner-query)) |
| `resolveOwner` | `protocol`, `sourceIp`, `sourcePort`, `targetIp`, `targetPort` | `owner` package string; empty Bundle when unknown ([Bridge connection owner query](#bridge-connection-owner-query)) |

Request: `ContentProvider.call(Endpoints.BRIDGE_METHOD_ATTACH, null, extras)` on authority
`app.tekit.bridge`, opened through `IActivityManager.getContentProviderExternal`.

| Extra key | Type | Meaning |
| --- | --- | --- |
| `daemon` | `IBinder` | The daemon's `IDaemonService` |
| `protocolVersion` | `int` | `Endpoints.PROTOCOL_VERSION` |
| `pid` | `int` | Daemon pid, must be positive |
| `uid` | `int` | Daemon uid, must equal `Binder.getCallingUid()` |

[`BridgeProvider`](../app/src/main/kotlin/app/tekit/BridgeProvider.kt) accepts only caller uid
`1000` for every provider method. `attach` requires all four extras (`SecurityException` otherwise);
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
| `nativeLibraryDir` | `String` | not read | Always empty; part of the reply key set |
| `primaryAbi` | `String` | not read | Always empty; part of the reply key set |
| `appUid` | `int` | required, `>= 0` | App's uid; the daemon's caller check |
| `userId` | `int` | required | The reply App's user; must equal the daemon target. A missing key is `PROTOCOL` |
| `packageName` | `String` | required | `app.tekit` |
| `sourceDir` | `String` | required | Installed APK path |
| `processSourceDir` | `String` | optional | APK path the App process was started from; differs from `sourceDir` when the process outlived a package replacement. A reply without it counts as a replaced process |
| `versionCode` | `int` | required | App version code |
| `versionName` | `String` | required | App version name |
| `signature` | `String` | required | Lower-case hex MD5 of the signer DER certificate |
| `md5` | `String` | required | Lower-case hex MD5 of the APK file |
| `size` | `long` | required | APK file size in bytes |
| `protocolVersion` | `int` | not read | Same protocol version |
| `session` | `long` | not read | Per-App-process random id |

[`AppBridge`](../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt) turns a missing required key,
an `appUid < 0`, a reply whose `userId` differs from the bridge's expected App user, a missing
`userId` or any malformed reply into `PROTOCOL`.

The daemon's instance lock also answers its target user. A `boot` start takes the instance over
when the holder targets another user, does not answer the target query, reports no version or is
older; a same-target, answerable holder at the same or newer build is kept and asked to attach
again. `daemon` starts replace the instance. The lock protocol is described in
[`DaemonLock`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt). The App links the daemon
binder to death; a call or stream whose daemon binder dies fails with `DISCONNECTED`, and a call with
no daemon registered fails with `UNAVAILABLE`. A re-attach makes the new session current; the
previous attachment stays as a handoff fallback.

### Session authorization

[`DaemonServer`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) resolves every caller UID
against the primary and companion sessions
([`SessionAccess`](../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt)). A UID that matches
neither session, or both sessions, is `PERMISSION_DENIED`. The primary session's UID keeps every
generic method, including `system.policy`, `system.permissions` and `system.repair`. The companion
session's UID may call only `system.hello` and `system.status` through the generic dispatcher
([`CompanionMethods`](../daemon/src/main/kotlin/app/tekit/daemon/CompanionMethods.kt)); every other
generic method, `callWithFile`/`callWithFiles`, `openTaskSnapshot` and the log streams are
`PERMISSION_DENIED` before dispatch. The companion session is generic-RPC read-only and does not
select the main-user ensure engine. The primary session's three ensure calls do; there is no
separate request-scoped main scope or main-scoped RPC (see
[Main-user target scope](#main-user-target-scope)).

The typed AIDL methods are the explicit exceptions to the companion generic allowlist. They
are not generic JSON-RPC methods and do not pass through the generic dispatcher or the exclusive
gate:

| Typed AIDL method | Primary session UID | Companion session UID |
| --- | --- | --- |
| `offerCompanionTun(String token, in PFD, callback)` | denied | allowed |
| `takeCompanionTun(out PFD[])` | allowed | denied |
| `withdrawCompanionTun(callback)` | allowed | allowed |
| `resolveCompanionOwner(protocol, sourceIp, sourcePort, targetIp, targetPort)` | allowed, requires a companion session | denied |

An unknown UID, a UID matching both sessions, or an unattached caller is `PERMISSION_DENIED` for
the companion TUN methods. The daemon holds one companion TUN descriptor and its token; its
ownership rules are in [Companion TUN descriptor](#companion-tun-descriptor). The companion generic
allowlist stays `system.hello` and `system.status`, and no generic companion method carries a
descriptor. The Companion uses the typed TUN channel as its VPN forwarder and follows the main
user's always-on selection; the primary session uses the duplicate and token in its core service.
The resulting control chain is in
[VPN process mode and control chain](#vpn-process-mode-and-control-chain).

`resolveCompanionOwner` is the typed connection-owner lookup, not a generic method and not part of
the TUN descriptor channel. Only the primary session may call it, and it performs a lookup only
while a companion session exists. A denied caller, a primary call without a companion session, or a
missing result returns null; it does not throw `PERMISSION_DENIED` for this method. The daemon's
`CompanionOwnerLookup` opens the main-user provider and calls `resolveOwner`; the Companion
provider's `ConnectionOwners` resolves the package. The primary App's `ConnectionOwners` routes
`companion-tun` lookups through the App-installed `CompanionOwnerBridge`, which calls this method;
a missing bridge, null result, failure or timeout is unknown and does not fall back to Managed
resolution. The call is synchronous and does not take the exclusive gate.

The primary session is the target-user App session; the companion session is the main-user App
session and exists only while the daemon target is not the main user. The first-session wait is the
primary session: a call waits up to 20 s for it, and the companion bridge starts only after the
primary session is published. Companion attach and detach do not replace the primary session or
publish packages, the installer, Ensure or first-session completion. Shutdown and exit stop both
bridges.

`system.status` returns a [`DaemonStatus`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt)
for the primary session: `appUid` is the primary App's UID (or `-1` without one) and `appConnected`
is true only while the primary session is published. The companion session has no field in
`DaemonStatus`; its presence does not make `appConnected` true. `system.hello` reports the daemon's
protocol, version, pid, uid and lifecycle state and does not name either App session.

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

### Bridge connection owner query

The provider's `resolveOwner` method requires the same caller uid `1000` and does not attach or
replace the daemon session. The request is:

| Extra key | Type | Meaning |
| --- | --- | --- |
| `protocol` | `int` | IP protocol passed to the connection-owner lookup |
| `sourceIp` | `String` | Source address text |
| `sourcePort` | `int` | Source port |
| `targetIp` | `String` | Target address text |
| `targetPort` | `int` | Target port |

The Companion main App process uses the
main-user Context's `ConnectionOwners` three-argument lookup to resolve the TCP/UDP connection owner
and returns the package. That resolver is created lazily once and kept resident for the process
lifetime; its close is paired with the provider lifecycle. An exception, an unknown owner or a
failed lookup returns an empty Bundle.

| Reply key | Type | Meaning |
| --- | --- | --- |
| `owner` | `String` | Resolved package; omitted when unknown or failed |

The daemon's `CompanionOwnerLookup` opens the main-user (user 0) provider and calls `resolveOwner`
under uid `1000`. It reads `owner` from the reply; a missing key or an empty string is treated as no
result. A lookup is one synchronous provider open and call on the daemon thread, not a cached table
snapshot. The App-side route by inbound name is in
[Connection owner resolver](#connection-owner-resolver).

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
| 8 | `oneway void offerCompanionTun(String token, in ParcelFileDescriptor tun, IDaemonCallback callback)` | Companion session only; same token closes the new duplicate and keeps the held descriptor; a different token replaces the held descriptor and closes the old one |
| 9 | `String takeCompanionTun(out ParcelFileDescriptor[] fd)` | Synchronous; primary session only; one-element array; returns a new duplicate; success frame result is `CompanionTunTake(token)`; `NOT_FOUND` when none is held |
| 10 | `oneway void withdrawCompanionTun(IDaemonCallback callback)` | Primary or companion session; releases and closes the held descriptor |
| 11 | `String resolveCompanionOwner(int protocol, String sourceIp, int sourcePort, String targetIp, int targetPort)` | Synchronous; primary session only and requires a companion session; returns the package or null; not a generic method |

The typed methods keep the companion generic allowlist at `system.hello` and `system.status`; they
do not use the generic dispatcher, the method table or the exclusive gate. For
`resolveCompanionOwner`, a denied caller, a missing companion session or a missing result returns
null. It is synchronous and its lookup is described in
[Bridge connection owner query](#bridge-connection-owner-query) and
[Connection owner resolver](#connection-owner-resolver).

[`IDaemonCallback`](../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl) has one method:
`oneway void onFrame(String frame)`, delivered at most once per call or stream.

`openTaskSnapshot`, `takeCompanionTun` and `resolveCompanionOwner` are synchronous transactions.
For `openTaskSnapshot` the
descriptor travels in the reply, so the reply is an encoded
[`Frame`](../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt). The descriptor carries the
task snapshot as JPEG. The caller passes a one-element array (otherwise `BAD_REQUEST`) and owns the
descriptor it receives. A task without a snapshot is `NOT_FOUND`. `takeCompanionTun` carries the
TUN descriptor in its one-element `out` array and returns an encoded frame whose successful result
is [`CompanionTunTake`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt), a
`CompanionTunTake(token: String)` with JSON `{"token":"..."}`. Its descriptor rules are in
[Companion TUN descriptor](#companion-tun-descriptor).

[`DaemonServer`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) handles `call`,
`callWithFile` and `callWithFiles` in this order: a call without a callback is dropped; the call
waits up to 20 s for the first primary session; the caller UID is resolved against the primary and
companion sessions, and an unknown or ambiguous UID is `PERMISSION_DENIED`; a blank method name is
`BAD_REQUEST`; a companion call to a method outside its allowlist or any companion file call is
`PERMISSION_DENIED`; a file call with no descriptor is `BAD_REQUEST`; an exclusive
method takes the gate ([Method table](#method-table)); then the params JSON is parsed
(`BAD_REQUEST` when unparsable) and the method is looked up (`UNKNOWN_METHOD` when absent). For a
file method the handler lookup comes before the parse. The three log streams and
`openTaskSnapshot` accept only the primary session's UID; a companion or unknown caller is
`PERMISSION_DENIED`.
[`DaemonClient`](../app/src/main/kotlin/app/tekit/DaemonClient.kt) waits 30 s for a reply
(`TIMEOUT` after that, `DISCONNECTED` when the binder dies) unless the caller passes a longer
deadline: install and update calls pass a deadline that covers their install timeout, and
`mdm.appListPlan` and `mdm.appListApply` pass 60 s and 300 s. The profile helpers extend their
deadlines over the daemon waits: `profileStatus` uses the 30 s default, `profileEnsure` passes the
request's `timeoutMs` plus 30 s, and `profileInstallSelf` passes twice `timeoutMs` plus 30 s
(readiness and install). `openTaskSnapshot` has its own 3 s timeout.

`DaemonClient.resolveCompanionOwner` is the typed connection-owner wrapper. The Managed Primary's
App-installed `CompanionOwnerBridge` calls it on a dedicated owner-lookup thread with a 5 s
timeout, separate from the generic request timeout. A binder failure, daemon death or timeout
returns null; after a timeout, subsequent owner lookups in that App process return null without
waiting. It does not fall back to the Managed user's `ConnectionOwners` resolution.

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

### Companion TUN descriptor

The typed companion TUN methods have a separate descriptor contract outside `callWithFile` and its
exclusive gate. The daemon's `CompanionTun` store holds at most one received TUN descriptor and its
token.

- `offerCompanionTun(token, in PFD, callback)` accepts only the companion session and takes a
  duplicate of the passed `ParcelFileDescriptor`. With no hold it stores the duplicate and token.
  With the same token already held it closes the newly received duplicate and keeps the held
  descriptor and token. With a different token it replaces the held descriptor, closes the old
  hold and stores the new descriptor and token. The offer does not close the caller's descriptor.
  The App's `DaemonClient` wrapper leaves that caller-owned descriptor open for the caller to close.
- `takeCompanionTun` accepts only the primary session and a one-element `out` array. The daemon
  writes a new duplicate into the array and keeps its own hold; the token is the
  `CompanionTunTake` success frame result. The caller owns and closes the returned descriptor. With
  no held descriptor the call reports `NOT_FOUND`.
- `withdrawCompanionTun` accepts the primary or companion session and releases the daemon's hold,
  closing its descriptor; the withdrawal carries no token. Daemon shutdown and exit also release and
  close a held descriptor.
- An unknown UID, a UID matching both sessions, or no attached session is `PERMISSION_DENIED`.
  These methods do not use the generic dispatcher or the exclusive gate, and their names are not
  entries in the [method table](#method-table). The generic companion allowlist is
  `system.hello` and `system.status`.
- The caller closes the descriptor it offered; the daemon closes its held duplicate and each
  descriptor it returns; the taker closes the returned duplicate. Each side closes its own copy
  exactly once.

## VPN process mode and control chain

`VpnProcessMode` is process-level in the App (`app.tekit.vpn`). Its `forwarder` flag is true only for
the Companion; Primary and Unsupported use the core mode (`false`). The Managed Primary's core
`VpnService` owns the profile, rules, rewriter and master switch, and its `vpnWanted` is the VPN
source of truth. The Companion's forwarder establishes only the main-user TUN; it does not read its
local profile or `vpnWanted` as a VPN switch.

The Primary's VPN control chain:

1. The Primary's `vpnWanted` and explicit policy actions send `DevicePolicy.vpnEnabled`; its
   handshake also sends the persisted policy. Only the Primary pushes policy.
2. On a managed target, the daemon's `mainEnsureEngine` maintains the main-user VPN gates and, while
   enabled, writes `Settings.Secure.always_on_vpn_app=app.tekit` and lockdown.
3. The Companion's forwarder follow watch reads the main user's `Settings.Secure.always_on_vpn_app`.
   It starts the forwarder when the selection is `app.tekit`, `consentIntent` is empty and the
   service is not `Running` or `Starting`, and stops a live forwarder when the selection names
   another package or is empty. The Unsupported role runs no track.
4. The forwarder's `CompanionTunChannel` offers its main-user TUN and token through
   `offerCompanionTun`. The Primary's core service takes a `CompanionTunLease` through
   `takeCompanionTun` before start and polls every 2 s while running; it sets
   `CoreOverrides.forwardTunFd` for the second inbound in the same mihomo core. A Companion
   withdrawal removes the override and the second inbound. A daemon-unavailable poll does not remove
   a descriptor the core already holds. The top-level TUN, rules and rewriter stay.
5. While the core resolves owners for `companion-tun`, its public `ConnectionOwners` calls the
   App-installed `CompanionOwnerBridge` (`DaemonCompanionOwnerBridge`), which makes a synchronous
   `resolveCompanionOwner` call to the daemon on a dedicated thread with a 5 s timeout. The daemon
   accepts only the primary session, requires a companion session, opens the main-user provider and
   calls `resolveOwner`; the Companion resolves with the main-user `ConnectionOwners` and the daemon
   returns the package. A missing bridge, unknown package, refusal, missing companion session,
   failure or timeout is unknown and does not fall back to Managed resolution. Each lookup is a
   synchronous provider open/call on the daemon thread, not a table snapshot. `DEFAULT-TUN`, null or
   any other name resolves locally for the Managed user.
6. A Primary switch-off sends `system.policy` with `vpnEnabled=false`, then calls `vpn.restore` and
   stops the core service only when the op reports no failure. The daemon clears the main user's
   always-on selection; the Companion follow watch then stops a live forwarder.

`CompanionTunChannel` is the App-side channel over the typed daemon methods, with
`offer(tun, token)`, `take(): CompanionTunLease?` and `withdraw()`: `offer` uses
`offerCompanionTun(tun, token)`, `take` uses `takeCompanionTun()` and `withdraw` uses
`withdrawCompanionTun` through the `DaemonClient` wrappers. The AIDL offer signature places the
token before the descriptor; the client wrapper takes the descriptor first and the token second.
`DaemonClient` exposes `offerCompanionTun(tun, token)` and
`takeCompanionTun(): CompanionTunLease?`, parsing the `CompanionTunTake` result token into
`CompanionTunLease(fd: ParcelFileDescriptor, token: String)`; `DaemonCompanionTunChannel` implements
the channel. The channel's internal sample is `CompanionTunSample`: `Absent`, `Offered(token)` or
`Unavailable`. The forwarder creates a new UUID token each time it establishes its main-user TUN,
offers the descriptor with that token every 5 s, including after a successful offer, so a daemon
that reconnects receives the same token again, and backs off after a failed offer. The core's poll
interval is 2 s. Descriptor ownership and close rules are in
[Companion TUN descriptor](#companion-tun-descriptor).

The core records the held token as `forwardTunToken`; the watcher keys on it. With no forward TUN
held, an `Offered(token)` sample attaches it (`Attach`) by setting `CoreOverrides.forwardTunFd` for
the second inbound. With a forward TUN held, the same token discards the newly taken duplicate
without a reload (`Discard`), a different token re-applies the profile with the new descriptor and
replaces the second TUN (`Replace`) while the top-level TUN, rewriter, controller and secret stay,
an `Absent` sample removes the override and the second TUN (`Detach`), and an `Unavailable` sample
or one with no token change keeps the current hold (`Keep`).

The forwarder reports `VpnState.Running("forwarder", "", 0)` while it runs. The forwarder service
starts no mihomo, rewriter, connection-owner resolver or local-admin window, reads no profile and
ignores reload; the Companion App's `BridgeProvider` lazily creates its main-user `ConnectionOwners`
only for `resolveOwner` queries. `STOP`, `onRevoke` and `onDestroy` withdraw its descriptor without a
token and close its own PFD. The core service uses the same `VpnState` states for its own
controller, secret and rewriter port.

The bootstrap grants the managed App its `android:activate_vpn` AppOp before the managed Primary
starts; the shell grants no `VpnService.prepare` consent. The App checks the prepare consent
intent. The Companion's AppOp and accessibility service remain configured for the main user.
`vpn.restore` is not a main-target-only method: the primary session may call it for a managed
target, and it acts on the main user's settings, packages and App UID. The four display methods are
also outside `MainScopedMethods`; the primary session may call them on a managed target, where they
address the main display (see [Main-user target scope](#main-user-target-scope)). `MainScopedMethods`
holds only `teardown` and `update.install`; the Companion generic allowlist remains
`system.hello` and `system.status`.

Boundaries: merged dual-end VPN status and UI are not implemented; real-device token replacement,
daemon reconnect, descriptor lifetime and the two-end forwarder/core path are not verified. The JVM
tests do not cover the cross-user provider/owner path, `ConnectivityManager`/`/proc/net`, or the
device path. Each owner lookup is per connection and synchronous, not a table snapshot. Without a
Companion, the Primary's core starts independently for the managed user, but the main user has no
VPN.

## mihomo profile overrides

The JNI facade accepts `CoreOverrides`, whose `forwardTunFd: Int?` defaults to `null`. A null value
adds no companion listener. A non-null value makes
[`profile.go`](../proxy/src/main/go/profile.go) add one synthetic inbound to `listeners`:

| Field | Value |
| --- | --- |
| name | `companion-tun` |
| type | `tun` |
| `file-descriptor` | the passed fd |
| stack | `gvisor` |
| MTU | `9000` |
| inet4 | `172.19.0.1/30` |
| inet6 | `fdfe:dcba:9876::1/126` |
| `dns-hijack` | `any:53` |
| `auto-route` | `false` |

The top-level TUN is the Managed Primary's own TUN, and both TUNs share the same mihomo core's
tunnel, rules and rewriter. The override carries a descriptor number, not a file path. The core
service sets `forwardTunFd` when it attaches a Companion TUN, replaces it when a different token
arrives (re-applying the profile while the top-level TUN, rewriter, controller and secret stay), and
removes it when the Companion withdraws the descriptor. A same-token re-offer closes its duplicate
and leaves the running second inbound unchanged. The Companion forwarder offers that descriptor with
its token. The second inbound is therefore added, replaced and removed in the same running core as
the lease changes.

## Connection owner resolver

The core's connection metadata reaches Kotlin through JNI with `Metadata.InName`. The top-level
TUN's inbound name is `DEFAULT-TUN`; the second TUN's name is `companion-tun`. `MihomoCore` calls the
four-argument resolver with that inbound name.

`ConnectionOwnerResolver` keeps the abstract three-argument method
`resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String?`. It adds a
four-argument overload with an `inboundName` parameter whose default implementation delegates to
the three-argument method. [`ConnectionOwners`](../vpn/src/main/kotlin/app/tekit/vpn/ConnectionOwners.kt)
is public and implements the routing overload.

- The three-argument call resolves the current user's packages; this is the Managed user's local
  path.
- The four-argument call routes by inbound name. `companion-tun` calls the App-installed
  `CompanionOwnerBridgeRegistry.bridge`; no installed bridge or a null answer is unknown and never
  falls back to the Managed user's resolution. `DEFAULT-TUN`, a null name and any other name
  delegate to the three-argument current-user resolution.
- On the Companion side, the `BridgeProvider`'s `resolveOwner` uses the main-user Context's
  `ConnectionOwners` three-argument path. The provider creates that resolver lazily once and keeps
  it resident for the process; its close is paired with the provider lifecycle.
- The Managed core's App-installed bridge is `DaemonCompanionOwnerBridge`. It calls
  `DaemonClient.resolveCompanionOwner` on a dedicated thread with a 5 s timeout; a failure or
  timeout is null, and after a timeout that App process answers later lookups with null without
  waiting.
- The daemon's typed `resolveCompanionOwner` accepts only the primary session, requires a companion
  session, and returns null on denial, no companion or no result. It bypasses the generic dispatcher
  and exclusive gate; the companion generic allowlist remains `system.hello` and `system.status`.
  The daemon's `CompanionOwnerLookup` opens the main-user provider and calls `resolveOwner`.

`TekitVpnService` registers `ConnectionOwners` as `MihomoCore.ownerResolver` only while process
lookup is enabled, and unregisters and closes it when `findProcess` turns off or the VPN stops. Each
lookup is a synchronous provider open/call on the daemon thread, not a table snapshot. Merged
dual-end VPN status/UI is not implemented; real-device token replacement, daemon reconnect,
descriptor lifetime and the two-end forwarder/core path are not verified. The JVM tests do not cover
the cross-user provider/owner path, `ConnectivityManager`/`/proc/net`, or the device path.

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

The param and result shapes are the serializers in
[`Models`](../protocol/src/main/kotlin/app/tekit/protocol/Models.kt). "Exclusive" is
[`MutatingMethods.requiresExclusive`](../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt).
A mutating method waits up to 5 s (`EXCLUSIVE_TIMEOUT_MS`) for a running exclusive operation and is
refused with `UNAVAILABLE` while another exclusive holds the instance or the instance is
starting/stopping. Read-only methods bypass the gate. The companion session's generic allowlist is
`system.hello` and `system.status`; the primary session keeps the full table. Companion generic
file calls, `openTaskSnapshot` and the log streams are refused before dispatch (see
[Session authorization](#session-authorization)). The typed companion TUN methods and
`resolveCompanionOwner` are outside this table and are authorized by session role (see
[AIDL](#aidl)).

### Main-user target scope

The daemon's target user selects the Ensure engine, the display used by the display methods, and
which handlers run only in the main-user scope. The main-target-only handlers are `teardown` and
`update.install`. They call
[`DaemonRuntime.requireMainTarget`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
which refuses a non-main target with `PERMISSION_DENIED`; the refusal message names the operation
and the daemon target.
[`MainScopedMethods`](../daemon/src/main/kotlin/app/tekit/daemon/MainScopedMethods.kt) holds this
list and builds the refusal. The target check runs before the operation reads its attachment or
plan.

The four display methods are not target-only. `DisplayHandlers` serves `display.baseline`,
`display.try`, `display.confirm` and `display.cancel` from the primary session on every daemon
target and keeps the attached-App check. The daemon target selects the display: a main target uses
the target display, and any other target uses the main display.
[`DaemonRuntime`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt) holds a target display
(`DisplayDensity`, `userId = target`) and a main display (`DisplayDensity`, `userId = 0`), both
using the primary session's `windowManager` binder; shutdown and exit close both. `display.baseline`
returns a baseline recorded for the selected display; when none is
recorded and `measure=true`, it measures the selected display and records the baseline, and when
none is recorded and `measure=false`, it returns `NOT_FOUND`. A daemon targeting a user other than
main does not touch or record the target display's baseline. `BootCoordinator` measures the startup
baseline only for a main target; a managed target obtains the main-display baseline through
`display.baseline` with `measure=true`. The Primary App's `Device` page density control calls these
methods, so a managed-target daemon changes the main user's display. The App persists
`display.baseDensity`, `display.targetDensity` and the open trial; it writes the trial before
`display.try` and clears it on confirm or cancel. No start or attach path settles a surviving trial,
and the handshake reads no display state. The daemon owns the ten-second trial timer and the
exit-hook rollback; the persisted trial is the recovery evidence when the daemon was killed. The
display flow is in [Display density](architecture.md#display-density).

`vpn.restore` is outside `MainScopedMethods`. The primary session may call it on a managed target,
where it acts on the main user: it uses `mainSettings`, `mainPackages` and the main App UID (the
companion session's App UID when present, otherwise the `app.tekit` UID from `mainPackages`) and
clears the main user's always-on/lockdown, main App and mdmservice `activate_vpn` AppOps and VPN
confirm dialog. The Companion generic allowlist does not include `vpn.restore`.

`system.policy`, `system.permissions` and `system.repair` have no target guard. They select the
Ensure engine by the daemon target: a main target uses the target-user engine, another target uses
`mainEnsureEngine`, and a missing engine is `UNAVAILABLE`. On a managed target these three methods
operate on the main user's policy and `PermissionSnapshot`, while the managed target's settings are
not written by the main-user engine. The primary session's UID may call them; the companion
session's generic allowlist is `system.hello` and `system.status` (see
[Session authorization](#session-authorization)).

Each engine is built from a
[`PolicyScope`](../daemon/src/main/kotlin/app/tekit/daemon/ensure/PolicyScope.kt) of settings,
packages, `appUid`, appOps and helperPolicy. For `target == main`, the target-user engine uses
`runtime.settings`, `runtime.packages`, the primary session's App UID, the daemon AppOps and helper
policy, and `includeAssistant = true`; its loop starts at primary attach with the default policy.
For another target, `mainEnsureEngine` is created on primary attach; its loop starts on the first
`system.policy`, which is applied before the loop starts, so the default policy does not write the
main user's settings. It uses a main-user `SettingsStore(providers, 0)` and `mainPackages`, shares
the AppOps and helper policy, and sets `includeAssistant = false`. Its `appUid` is the companion
session's App UID when present; otherwise it is `mainPackages.getPackageUid(app.tekit)`, and a
`NOT_FOUND` lookup yields a null UID. The main user has no dock UI, so the Assistant ensurer does
not run in `mainEnsureEngine`; Bluetooth, USB debugging, accessibility, VPN, DocumentsUI and
persistent apps are included. Before the first `system.policy`, a pass uses the default policy;
`system.repair` before the first `system.policy` runs a pass with that default, and
`system.permissions` reads the snapshot and does not start the loop. The target-user engine for a
main target starts its loop at primary attach; the main-user engine for another target starts its
loop on the first `system.policy`. The managed Primary's handshake pushes a policy and reads the
permission snapshot, while the main Companion handshake pushes none. The settings Ensure writes are
outputs, not the source of the policy.

`system.stop`, `system.restart`, `system.reboot`, `system.startActivity`, `profile.*`, `mdm.*`,
`ifly.login`, tasks and usage are outside the rule and keep their own target semantics.
`profile.installSelf` is outside this rule and remains subject to the profile methods' separate
main-target requirement, which returns `BAD_REQUEST` on a non-main target. The check follows the
daemon target, not the App runtime role. No request-scoped main session or explicit main-scoped RPC
carries a main target to a daemon targeting another user; the daemon target alone selects the
Ensure engine and decides the main-target-only handlers. `vpn.restore` is a fixed main-user
operation and does not change the daemon target. The main-user Companion session is not a
generic main scope: its generic allowlist is `system.hello` and `system.status`, and it cannot call
the three Ensure methods. The typed companion TUN methods are the descriptor exception, and the
typed `resolveCompanionOwner` is the primary-only owner-lookup exception. The VPN split has the
Managed Primary as the sole owner of the profile, rules, rewriter and switch with one mihomo core;
it takes the main-user TUN lease into the same core as a second inbound; a different token replaces
the second inbound while the top-level TUN, rewriter, controller and secret stay. The main-user
Companion's forwarder creates a new UUID token with each TUN, offers that descriptor with the token
and follows the main user's always-on selection. The daemon's `mainEnsureEngine` maintains the
main-user VPN system gates. The Companion session is not a policy or VPN switch path: its generic
allowlist is `system.hello` and `system.status`. For `companion-tun`, the Managed core's public
`ConnectionOwners` resolves through the App-installed `CompanionOwnerBridge`, the daemon's typed
`resolveCompanionOwner` and the main-user provider's `resolveOwner`, which uses the Companion's
main-user `ConnectionOwners`; a missing bridge or result, refusal, missing companion session, failure
or timeout is unknown and does not fall back. Merged dual-end VPN state/UI is not implemented;
real-device token replacement, daemon reconnect, descriptor lifetime and the two-end forwarder/core
path are not verified. Without a Companion, the Primary's core starts independently, but the main
user has no VPN. The Managed Primary's core `VpnService` serves the managed user and is outside this
main-user scope. Teardown and self-update through a managed-target daemon, profile self-management
and old main-user import are not implemented. Real-device
`setForcedDisplayDensityForUser`/`clearForcedDisplayDensityForUser` on the main user through the
managed Primary's App-supplied `windowManager` binder are not verified: OEM permission and SELinux
behavior, rollback and closing both display wrappers are not covered by JVM tests. The Companion's
automatic activation starts the daemon for the managed-profile
marker user, never user 0; without a Companion the Primary's manual EngineerMode command starts it.
The main Companion has no UI, and the first bootstrap starts the managed-target daemon directly
through its engineering-mode command.

The catalogue and the package are separate interfaces: `mdm.rowWrite` and `mdm.rowDelete` change only
`APP_INFO`, `mdm.apps` reads it with the main user's installed versions, `mdm.install` installs only
a main-user package whose row already exists with the same version, and `mdm.uninstall` uninstalls
only the main-user package. A system-app uninstall leaves the row in place; a managed uninstall calls `mdm.uninstall` and then
`mdm.rowDelete`. `mdm.appListPlan` only reads the catalogue and computes the plan;
`mdm.appListApply` writes and deletes only the selected rows. Neither installs nor uninstalls a
package.

The daemon's target user applies to Settings.Secure and the settings-provider `_user` argument,
package queries and enabled settings, recent tasks, usage foreground and `system.startActivity`;
the display methods select the display by daemon target as described above. The `mainEnsureEngine`
PolicyScope is the main-user exception and uses main-user settings and packages. `Settings.Global`
is device-wide. `teardown` and `update.install` require the main target; `update.install` writes and
rolls back the self row. `mdm.*`, `ifly.login` and the MDM catalogue use the main user, and
`mdm.install` and `mdm.uninstall` act only on the main user. The profile methods are served only
while the daemon targets user 0; another target is `BAD_REQUEST`.
`profile.installSelf` acts on the managed profile user named by `profileUserId`, not on the daemon
target. The daemon target is set only when the process starts.

`AppListPayload` carries `dataList` and `keepPackages`; the App sends
`managedApps + mdmScope + installClaims` package names as the keep set. Every catalogue row absent
from `dataList`, not in `keepPackages` and not `app.tekit` is a deletion candidate;
`mdm.appListApply` deletes only the selected ones. `mdm.reconcile` applies its own narrower scope
rule when called; the current App handshake does not call it.

Continuous logging uses the AIDL streams; there is no JSON-RPC log method.

`system.policy` is the idempotent desired state. The mutating one-shot methods are ops: `vpn.restore`,
`teardown`, install/update, display changes and stop/restart. The App sends an op only with a live
daemon session and keeps no local op queue. `teardown` is the one exception: without a daemon the App
offers a partial manual uninstall that can only drive the system uninstaller and leaves system
settings behind.

`DevicePolicy` is `{usbDebugging, allowDocumentsUi, allowBluetooth, vpnEnabled, alwaysRunApps}`.
`vpnEnabled` is the Primary's master intent; the daemon never changes it. While it is `false`, the
three VPN ensurers return without writing. The Primary's switch-off sends this policy and then the
separate `vpn.restore` op: the op returns the failed items, and the Primary stops its core VPN only
when that list is empty. On a managed target `vpn.restore` acts on the main user; clearing the main
user's always-on selection stops a live Companion forwarder. `VpnRestoreResult` is
`{failures: [{step, error}]}` with step `ALWAYS_ON`, `APP_OPS` or `CONFIRM_DIALOG` and `error` an
`RpcError`. `PermissionSnapshot` is the four gates `accessibility`, `vpnAppOp`, `alwaysOnVpn` and
`lockdown`.

### Primary and companion handshakes

[`ProductRuntime`](../app/src/main/kotlin/app/tekit/ProductRuntime.kt) publishes the connection,
build relation and status from `system.hello` and `system.status`. For a `PRIMARY` App the handshake
serializes two further calls in `vpnPolicyLock`: it first sends `system.policy` with
`snapshot.state.config.toDevicePolicy(vpnEnabled = snapshot.state.vpnWanted)` and then reads
`system.permissions`. Under a managed target the returned `PermissionSnapshot` is the main user's
four gates. The handshake tolerates `UNKNOWN_METHOD` for these calls; a daemon disconnect or a
superseded session aborts it. Explicit UI policy pushes retain their own error
semantics. The Primary's `startVpn`, `disableVpn` and `observeVpnStops` controls act only in the
`PRIMARY` role.

A `COMPANION` App's handshake sends only `system.hello` and `system.status`; it sends no policy and
reads no permissions. Its forwarder follow watch reads the main user's always-on selection instead
of its own `vpnWanted`. No handshake sends `mdm.reconcile`, settles a display trial, removes an
engineering-mode task or sends `system.restart`.

## Managed profile

The profile methods operate on the managed child users of user 0. `profile.status`,
`profile.ensure` and `profile.installSelf`
([`ProfileHandlers`](../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileHandlers.kt)) are
served only when the daemon target is the main user; any other target is `BAD_REQUEST`. They require
an attached App session and return `UNAVAILABLE` without it; `profile.installSelf` also requires the
session package to be `app.tekit` (`PERMISSION_DENIED` otherwise). `profile.status` is read-only;
`profile.ensure` and `profile.installSelf` are exclusive. Process behavior is in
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
`ProfileInstallSelfParams` is `{profileUserId: Int, timeoutMs: Long}`. The bounds are:

| DTO | Field | Rule |
| --- | --- | --- |
| `ProfileEnsureParams` | `name` | Nonblank; blank is `BAD_REQUEST` |
| `ProfileEnsureParams` | `timeoutMs` | 1 to 120000 ms; outside is `BAD_REQUEST` |
| `ProfileInstallSelfParams` | `profileUserId` | 1 to 99999; outside is `BAD_REQUEST` |
| `ProfileInstallSelfParams` | `timeoutMs` | 1 to 600000 ms; outside is `BAD_REQUEST` |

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

`InstalledPackage` is `{packageName: String, versionCode: Int, versionName: String, sourceDir:
String}`; `packageName` is `app.tekit` and `versionName` falls back to the version code string when
blank.

## Bootstrap profile helper

The first bootstrap writes `/sdcard/tekit/profile.sh`; the engineering-mode page runs it as uid
1000, and it starts the helper from the installed main-user App APK:

```text
/system/bin/env CLASSPATH=<mainSourceDir> /system/bin/app_process /system/bin app.tekit.daemon.ProfileSetupMain --packages /sdcard/tekit/system-packages.txt --result /sdcard/tekit/profile.result
```

[`ProfileSetupMain`](../daemon/src/main/kotlin/app/tekit/daemon/ProfileSetupMain.kt) runs only as
uid 1000 (`Endpoints.SYSTEM_UID`) and accepts exactly one `--packages <file>` and one
`--result <path>`, in either order; both values must be nonblank. The bootstrap writes the main
user's `FLAG_SYSTEM` packages to the packages file, sorted and deduplicated. The file lists one
package name per line; blank lines and surrounding whitespace are ignored. Each listed package is
treated as a system package and the profile's disallowed list uses the retained set described in
[architecture.md](architecture.md#managed-profile). The helper writes the result file itself:
`userId=<id>` on success and `error=<reason>` on failure when the result path is known, one line in
both cases.

`profile.sh` waits at most 120 s for the helper and writes `profile.status` last with
`rc=<exit code> timeout=<yes or no>`. A helper exit code of 0 without a non-empty result file is
reported as `rc=1`; a helper still running at the wait limit is killed and reported as
`rc=124 timeout=yes`. The bootstrap requires `profile.status` `rc=0 timeout=no` and `profile.result`
`userId=<id>` for a child user id.

The helper reads and writes the device-global `Settings.Global` marker
`tekit_managed_profile_user` (`Endpoints.MANAGED_PROFILE_USER_KEY`); its value is the decimal user
id of the managed child. It reads the main user's profile group. Its decision is:

| Marker | Managed children of user 0 | Result |
| --- | --- | --- |
| absent | none | create `tekit`, parent 0, `FLAG_MANAGED_PROFILE`, disallowed packages; write the marker immediately |
| absent | one or more | conflict `existing_without_marker` |
| present, not an integer in 1..99999 | any | conflict `marker_invalid` |
| present, valid id | none | conflict `profile_missing` |
| present, valid id | more than one | conflict `multiple` |
| present, valid id | one, with a different id | conflict `profile_mismatch` |
| present, valid id | one, named by the marker, disabled | conflict `disabled` |
| present, valid id | one, named by the marker, quiet | conflict `quiet` |
| present, valid id | one, named by the marker, enabled and not quiet | adopt |

The helper writes no profile owner and never queries the owner. It starts the selected profile in
the background when it is not running and waits up to 60 s for it to be running, unlocked and
initialized. It never enables or un-quiets an existing profile and never replaces an existing
marker. A failure leaves the profile and marker in place. The host `install` phase reads the marker with
`settings get global tekit_managed_profile_user`, requires a positive integer, and then checks
`pm list packages --user <id> app.tekit` for the managed App.

## Bootstrap installs

The bootstrap performs two shell-owned PackageInstaller sessions with installer package
`com.android.packageinstaller`: the main-user session targets user 0, and the managed session
targets the user id named by the marker. Both share the global `install_whitelist`. The managed
install writes no MDM row and sends no OEM refresh. The managed App's source directory is read with
the hidden `IPackageManager.getPackageInfo(app.tekit, 0, <id>)` for that user. Both App users receive
storage permission grants. The managed App receives `android:activate_vpn` before the managed
Primary starts; the main Companion receives its own AppOp and accessibility settings. The shell
grants the AppOps but no `VpnService.prepare` consent: the App checks the prepare consent intent.
The bootstrap starts the managed Primary with
`am start -W -n app.tekit/.SettingsActivity --user <id>`; the main Companion is not started.

## Daemon launch command

[`DaemonLaunch.command`](../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt) builds the
single-line command that starts the daemon from an installed App APK:

```text
/system/bin/env CLASSPATH=<sourceDir> /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <userId>
```

`sourceDir` must be nonblank and contain no whitespace, and `userId` must be 0..99999. The
engineering-mode page splits the line on whitespace and does not expand quoting, so the command is
one line with no quotes. The first bootstrap submits it on the page for the managed user and waits
for `pidof tekit-daemon`; the Status page's manual activation entry uses the same builder for the
App's current user, and the Companion automatic activation uses it with the Companion's own
installed source dir and the managed-profile marker user.
[`DaemonCommand`](../app/src/main/kotlin/app/tekit/DaemonCommand.kt) delegates
to it, and the bootstrap does not write the command under `/sdcard`. `update.install` and
`system.restart` start the daemon from the installed APK through their own `daemon` arguments.

## Companion automatic activation

The main-user Companion starts tekit-daemon through the engineering-mode automation when no daemon
is available. [`CompanionTarget`](../app/src/main/kotlin/app/tekit/CompanionTarget.kt) reads the
target from the device-global `Settings.Global` marker `tekit_managed_profile_user`
(`Endpoints.MANAGED_PROFILE_USER_KEY`); only an integer in 1..`MAX_USER_ID` is a target. A missing,
malformed or out-of-range marker, or a failed Settings read, yields no target and never falls back to
user 0. There is no other automatic target source.

The automatic attempt runs only in the `COMPANION` role, with the accessibility service connected,
the screen unlocked, no attached or running daemon, `AppConfig.autoActivation` enabled in the
Companion's own `app-state.json`, no attempt mark in the current boot/package period
([`ActivationAttempts`](../app/src/main/kotlin/app/tekit/ActivationAttempts.kt)), and no suppression
for the current boot; a missing target fails the attempt. The trigger points are the Companion
startup after unlock, accessibility-service connect, `ACTION_USER_PRESENT` and the daemon-death
listener. The command is
[`DaemonLaunch.command`](../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt) with the
Companion's own installed `sourceDir` and the marker user. The success signal is the daemon's
companion-session attach: the daemon starts its companion bridge only after the primary session is
published, so that attach implies the Primary is connected. A failed or stopped attempt is not
automatically retried in the same boot/package period. Without a Companion or its accessibility
service, the Primary manual EngineerMode command remains the path.

The daemon's `system.stop` handler writes the current `Settings.Global.BOOT_COUNT` string to the
device-global `Settings.Global` key `tekit_auto_activation_suppressed_boot`
(`Endpoints.AUTO_ACTIVATION_SUPPRESSION_KEY`) before it shuts down. A missing boot count or a failed
read or write is logged and the stop still proceeds. `system.restart` and teardown do not write the
suppression. [`CompanionSuppression`](../app/src/main/kotlin/app/tekit/CompanionSuppression.kt)
compares the current `BOOT_COUNT` with that value: equal values suppress automatic activation for
that boot; a missing, malformed or different value, or a failed read, does not suppress. A Primary
deliberate stop is therefore not followed by an automatic restart in the same boot; a later boot
resumes automatic activation. The manual direct command remains available.

## Installer appConfig

The host installer config's `appConfig` member is opaque JSON. The installer
([`boot/installer/pipeline.js`](../boot/installer/pipeline.js)) writes its source text to a
temporary file, pushes it to `/data/local/tmp/tekit-installer-app-config.json` and passes that path
to the bootstrap helper as `--app-config <path>`. The helper
([`BootstrapMain`](../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)) reads those bytes,
Base64-encodes them without line wrapping and starts the managed Primary with
`am start -W -n app.tekit/.SettingsActivity --user <id> --es
app.tekit.installer.APP_CONFIG <base64>`. The main Companion is not started and receives no extra;
its automatic activation reads `autoActivation` from its own `app-state.json`. A
missing, unreadable or larger-than-64 KiB file fails the bootstrap. The installer removes the pushed
file afterwards.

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
`SettingsActivity` reads the extra only in a `PRIMARY` process; the bootstrap starts it in the
managed profile, where the App process is that `PRIMARY`.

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
| `config.autoActivation` | `Boolean` | `true` | App-side; the Companion automatic activation reads it from the Companion's own `app-state.json` |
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
- `vpnWanted` is the VPN master intent of the App process's state file. For the Managed Primary it
  is the VPN source of truth: its Network switch and core VPN watch use it, and
  `AppConfig.toDevicePolicy(vpnEnabled)` builds the `DevicePolicy` that the Primary handshake and
  explicit UI policy actions send to the daemon. The Companion does not use its own `vpnWanted` as a
  VPN switch; its forwarder follows the main user's always-on selection. The per-user state files
  remain, and merged dual-end VPN status/UI state is not implemented. `DevicePolicy` carries
  `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `vpnEnabled` and `alwaysRunApps`.
  Telemetry, local policy, the auto-activation setting, process lookup and log collection stay in
  the App. A fresh-install `config` is applied from the
  [installer appConfig](#installer-appconfig) when the managed Primary's `SettingsActivity` reads
  it; the main Companion is not started with the extra and its automatic activation reads the
  setting from its own `app-state.json`.
- `installClaims` record an install whose result is unknown. The install path writes the claim
  before the row write and clears it on a definite result; a possibly executed failure keeps it.
  No current startup handshake sends `mdm.reconcile` or settles an open claim.
- `update.phase` is the `UpdatePhase` enum name (`IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`,
  `FAILED`). It is the crash-recovery record for self update.
- `display` is the App-persisted density record. The App writes the trial before calling
  `display.try` and clears it on confirm/cancel. The daemon's display choice follows its target:
  the target display for a main target and the main display otherwise. No start or attach path
  settles a surviving trial; the handshake reads no display state. The daemon owns the ten-second
  timer and the exit-hook rollback; the persisted record is the recovery evidence when the daemon
  was killed.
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
`HelloResult.daemonVersionCode` with the App's code. A matching build publishes the connected
session state; both an older and a newer daemon are reported as a version mismatch and the
handshake starts no restart.
