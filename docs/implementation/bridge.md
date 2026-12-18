# bridge

Implementation contract for the App ↔ `tekit-daemon` bridge: the App's exported ContentProvider, the
daemon's binder, the attach/session handshake, the AIDL surface, descriptor ownership, the companion
TUN channel and the connection-owner lookup. Provider/binder/uid/SELinux constraints are in
[`primitives/10-bridge.md`](../primitives/10-bridge.md) and
[`primitives/01-provider.md`](../primitives/01-provider.md). Cross-user transport verification
boundaries are in
[architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`BridgeProvider.kt`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt),
[`AppBridge.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt),
[`AppSession.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/AppSession.kt),
[`AppBridgeTargets.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeTargets.kt),
[`DaemonServer.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt),
[`SessionAccess.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt),
[`DaemonClient.kt`](../../app/src/main/kotlin/app/tekit/DaemonClient.kt),
[`DaemonRegistry.kt`](../../app/src/main/kotlin/app/tekit/DaemonRegistry.kt),
[`IDaemonService.aidl`](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl),
[`IDaemonCallback.aidl`](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl). Endpoint
names and values are in [protocol.md#endpoints](protocol.md#endpoints).

## Direction and bridges

The daemon attaches to the App; the App never binds the daemon. The App exposes a ContentProvider at
`BRIDGE_AUTHORITY`. The daemon opens it through `IActivityManager.getContentProviderExternal` in the
user whose App is to be attached.

A daemon instance has one target user (a managed profile) and owns two bridge loops:

| Bridge | Provider user | Expected reply user | Sessions published |
| --- | --- | --- | --- |
| Primary | daemon target | daemon target | `session` (the managed-target App) |
| Companion | user 0 | user 0 | `companionSession` (the main-user App) |

The companion bridge starts only after the primary session is published. The primary session is the
only session that can publish the package service, installer, Ensure engine and first-session
completion. The companion session does not replace or clear the primary session.

`AppBridge` opens the provider, calls `attach`, keeps the provider binder linked for death
notification, and retries the attach every 1 s while no reply arrives. After a successful attach it
waits for either binder death or a reattach request. `DaemonRegistry` records the daemon binder in
the App and publishes exactly one ordered change per attach/death; a replaced attachment is kept in
a superseded list so an overlapping handoff in either order leaves a live daemon current.

## Attach request

Request key/value types (`Bundle` extras):

| Key | Type | Value |
| --- | --- | --- |
| `BRIDGE_EXTRA_DAEMON` | `Binder` | `IDaemonService` binder |
| `BRIDGE_EXTRA_PROTOCOL` | `Int` | `Endpoints.PROTOCOL_VERSION` |
| `BRIDGE_EXTRA_PID` | `Int` | `Process.myPid()` |
| `BRIDGE_EXTRA_UID` | `Int` | `Process.myUid()` |

`BridgeProvider.call` checks `Binder.getCallingUid() == SYSTEM_UID` for every bridge method. The
attach method then:

1. requires a non-null extras bundle and daemon binder;
2. requires `protocolVersion == PROTOCOL_VERSION` (`IllegalStateException` otherwise);
3. requires `pid > 0`;
4. requires `uid == Binder.getCallingUid()` (`SecurityException` otherwise);
5. obtains the `IDaemonService` stub, records the attachment in `DaemonRegistry`, and returns the
   reply bundle built in the same `attaching` scope.

`DaemonRegistry.attaching` increments a counter the App uses as `isAttaching()`; the first attach
hashes the whole APK, so the App waits longer for a running attach.

## Attach reply

Reply keys:

| Key | Type | Value |
| --- | --- | --- |
| `BRIDGE_REPLY_PACKAGE_MANAGER` | `Binder` | `IPackageManager` from `ActivityThread.getPackageManager()` |
| `BRIDGE_REPLY_PACKAGE_INSTALLER` | `Binder` | `IPackageManager.getPackageInstaller()` binder |
| `BRIDGE_REPLY_WINDOW_MANAGER` | `Binder` | `window` service binder |
| `BRIDGE_REPLY_ACTIVITY_TASK_MANAGER` | `Binder` | `activity_task` service binder; absent on Android 9 |
| `BRIDGE_REPLY_USAGE_STATS_MANAGER` | `Binder` | `usagestats` service binder |
| `BRIDGE_REPLY_NATIVE_LIBRARY_DIR` | `String` | empty string |
| `BRIDGE_REPLY_PRIMARY_ABI` | `String` | empty string |
| `BRIDGE_REPLY_APP_UID` | `Int` | App uid |
| `BRIDGE_REPLY_APP_USER_ID` | `Int` | App user id |
| `BRIDGE_REPLY_PACKAGE` | `String` | App package name |
| `BRIDGE_REPLY_SOURCE_DIR` | `String` | installed APK source directory |
| `BRIDGE_REPLY_PROCESS_SOURCE_DIR` | `String` | APK directory of the running App process, captured at provider `onCreate` |
| `BRIDGE_REPLY_VERSION_CODE` | `Int` | App version code |
| `BRIDGE_REPLY_VERSION_NAME` | `String` | App version name |
| `BRIDGE_REPLY_SIGNATURE` | `String` | MD5 of the signing certificate bytes |
| `BRIDGE_REPLY_MD5` | `String` | MD5 of the installed APK file |
| `BRIDGE_REPLY_SIZE` | `Long` | APK file size |
| `BRIDGE_REPLY_SESSION` | `Long` | random positive session id per App process |
| `BRIDGE_EXTRA_PROTOCOL` | `Int` | protocol version (also returned in the reply) |

The two empty library keys satisfy a daemon that requires both keys to attach. The daemon's
`AppBridge.sessionFrom` reads neither `session` nor the reply `protocolVersion`; the checked protocol
version is the attach request's `BRIDGE_EXTRA_PROTOCOL`. `BridgeProvider`
computes the APK digest once per process per `sourceDir` and size. The package binders and service
binders are obtained by reflection. The provider supports only `attach` and `resolveOwner`; other
methods throw `UnsupportedOperationException`, and the cursor/write methods throw.

Daemon-side reply validation (`AppBridge.sessionFrom`):

- requires `packageManager`, `packageInstaller`, `windowManager`, `usageStatsManager`, `packageName`,
  `sourceDir`, `versionCode`, `versionName`, `signature`, `md5`; `appUid >= 0`;
- requires `BRIDGE_REPLY_APP_USER_ID`; a missing user key or a user other than the bridge's expected
  user is `PROTOCOL`;
- `processSourceDir` may be absent (null);
- `activityTaskManager` may be absent;
- a reply whose `processSourceDir != sourceDir` is a process running a replaced APK
  (`AppProcessAnswer.REPLACED`);
- a `PROTOCOL` failure is retried by the attach loop; a malformed reply is not published.

`AppSession` fields: `appUid`, `userId`, `packageName`, `sourceDir`, `processSourceDir?`,
`versionCode`, `versionName`, `signature`, `md5`, `size`, `packageManager`, `packageInstaller`,
`windowManager`, `activityTaskManager?`, `usageStatsManager`.

`AppBridge.announce(timeoutMs)` pushes the binder once before the instance lock and returns
`ANSWERED`, `PERSISTENT` (the App process is persistent and runs a replaced APK) or `NO_ANSWER`. An
App process that outlived its package replacement is ended once when it is not persistent; a
persistent process is rebuilt through the OEM persistent-app list by the runtime. The announce
retries every 200 ms up to 30 s.

## App-side daemon client

`DaemonClient` is the App's only RPC path to the daemon. It offers `call`, `callWithFile`,
`callWithFiles`, the log stream starters and the synchronous task-snapshot / TUN / owner methods.

| Parameter | Value |
| --- | --- |
| Default generic RPC deadline | 30 s (`TIMEOUT_MS`) |
| Snapshot call deadline | 3 s on a single dedicated thread; a timeout disables snapshot reads for the process |
| Companion TUN take deadline | 3 s on a dedicated thread; a timeout disables later takes with `TIMEOUT` |
| Owner lookup deadline | 5 s on a dedicated thread; a timeout disables later lookups to `null` |
| Log stream call | oneway; the App closes its sink after the binder call |
| Failure mapping | dead binder `DISCONNECTED` (`mayHaveExecuted`), no reply `TIMEOUT`, a failure frame keeps its code |
| Binder death during a call | `DISCONNECTED` |

Every generic call encodes params with `WireJson`, waits for one `IDaemonCallback.onFrame` frame,
and decodes the result with the method's serializer. One-shot callbacks deliver at most once.

## Session authorization

The daemon resolves a caller UID against the two App UIDs:

| Caller UID | Role |
| --- | --- |
| primary App UID | `PRIMARY` |
| main-user companion App UID | `COMPANION` |
| neither | none → `PERMISSION_DENIED` |
| both | none → `PERMISSION_DENIED` |

Primary may call every generic method except companion-only operations: a primary call to
`dock.open` is `PERMISSION_DENIED` before dispatch. Companion may call only `system.hello`,
`system.status` and `dock.open`; any other generic method, including any file method, is
`PERMISSION_DENIED` before dispatch. The companion allowlist and the companion-only set are the two
sets in `CompanionMethods`; `SessionAccess` applies both and typed AIDL methods check their roles
separately.

`companion.setup` is a primary-session generic call: the primary session dispatches it like any other
exclusive primary method, and its handler requires the attached primary session and holds the
exclusive gate for the whole run. A companion call to `companion.setup` is refused by the allowlist.

Dispatch order in `DaemonServer.dispatch`:

1. wait up to 20 s for the first primary session (`firstSession`);
2. resolve role; refuse unknown/no session;
3. require a non-blank method name;
4. apply the session allowlist (including the primary's refusal of companion-only methods);
5. refuse a companion file call;
6. require at least one descriptor for a file method;
7. take the exclusive gate for a `MutatingMethods` entry (5 s wait, `UNAVAILABLE` on timeout or a
   non-serving instance);
8. decode params and run the handler;
9. close the received descriptors after the handler;
10. send the frame through the one-shot callback.

The companion session exists only after the primary session is published and its bridge attaches;
before that, a companion App call has no matching session role and is refused. The Companion's dock
trampoline waits and retries only the attach-race failures (`UNAVAILABLE`, `DISCONNECTED`,
`PERMISSION_DENIED`) within its bounded window; the daemon ACL itself stays strict and the handler
rechecks the companion session and the managed target on every `dock.open` call. `dock.open` is not
exclusive and carries no target or component: it always serves the daemon's fixed managed target
through its fixed component.

A descriptor passed to `callWithFile`/`callWithFiles` is duplicated by the binder transaction. The
App closes its copy in `DaemonClient` after the call regardless of outcome. The daemon closes every
received descriptor in a `finally` after the handler and before the reply. Two descriptors outlive
the call: a log stream sink belongs to `LogStreams` until the stream ends, and an accepted companion
TUN belongs to `CompanionTun` under its token.

## AIDL surface

`IDaemonService` is the daemon binder. Its transaction order is frozen and append-only:

| # | Method | Direction / result | Authorization |
| --- | --- | --- | --- |
| 1 | `oneway call(method, paramsJson, callback)` | one-shot `IDaemonCallback` frame | per `SessionAccess` and `CompanionMethods`: primary except companion-only, companion allowlist |
| 2 | `oneway callWithFile(method, paramsJson, in fd, callback)` | one-shot frame | primary only |
| 3 | `oneway callWithFiles(method, paramsJson, in fd[], callback)` | one-shot frame | primary only |
| 4 | `String openTaskSnapshot(taskId, out fd[1])` | encoded frame; descriptor in the array | primary only |
| 5 | `oneway startLogStream(fd sink, callback)` | stream end frame | primary only |
| 6 | `oneway startDmesgStream(fd sink, callback)` | stream end frame | primary only |
| 7 | `oneway startLogcatDump(fd sink, callback)` | stream end frame | primary only |
| 8 | `oneway offerCompanionTun(token, in fd, callback)` | frame | companion only |
| 9 | `String takeCompanionTun(out fd[1])` | frame whose result is `CompanionTunTake(token)` | primary only |
| 10 | `oneway withdrawCompanionTun(callback)` | frame | primary or companion |
| 11 | `String resolveCompanionOwner(protocol, sourceIp, sourcePort, targetIp, targetPort)` | owner package or `null` | primary, while a companion session is attached |

`IDaemonCallback.onFrame(frame)` is `oneway` and carries one encoded `response` or `failure` frame.
A null callback makes the daemon drop the call; the received descriptors are closed. A new AIDL
method is appended at the end; existing transaction order does not change.

Typed methods bypass `Handlers`, the exclusive gate and the session allowlist. `openTaskSnapshot`
and `takeCompanionTun` are synchronous because their descriptor travels in the transaction, not in a
reply frame; the caller passes a one-element array. A task without a snapshot, or a daemon with no
held TUN, answers a failure frame with `NOT_FOUND`.

### Task snapshot and log streams

`openTaskSnapshot` encodes a frame with `id` 0 and an empty result; the caller closes the returned
descriptor. `SystemTasks.openSnapshot` writes JPEG (quality 85) into the pipe on a worker thread.
`LogStreams` starts `/system/bin/logcat -b all -v threadtime` for `startLogStream`,
`/system/bin/dmesg -r` for `startDmesgStream`, and `/system/bin/logcat -b all -v threadtime -d` for
`startLogcatDump`; each worker copies into the sink, closes it once, waits for the child to end and
delivers one end frame (`response` or `failure`).

## Companion TUN channel

`CompanionTun<ParcelFileDescriptor>` holds at most one descriptor and its token.

| Operation | Rule |
| --- | --- |
| `offer(tun, token)` | No held TUN: store both. Same token: keep the held descriptor and close the offered duplicate. Another token: replace the held descriptor and close the replaced one. The daemon owns the offered descriptor after acceptance. |
| `take()` | Returns a new duplicate and the held token; the held descriptor stays for later takes. |
| `withdraw()` / `close()` | Closes and clears the held descriptor and token; idempotent. |

The daemon server authorizes offer from the companion role, take from the primary role and withdraw
from either. `takeCompanionTun` rejects a missing descriptor with `NOT_FOUND`; a bad token or
malformed result is `PROTOCOL`. A TUN offer with a blank token is `BAD_REQUEST`. The App side
(`CompanionTunChannelRegistry`) is installed in `TekitApplication` over `DaemonClient`; the forwarder
service offers its TUN and token with a fixed 5 s re-offer interval and withdraws when it stops. The
primary core takes a lease before start and polls every 2 s while running; the token is used to
decide keep/attach/replace/detach (see [vpn-runtime.md](vpn-runtime.md)).

## Connection-owner lookup

The managed core runs the App-installed `CompanionOwnerBridge`. For mihomo's `companion-tun` inbound
the bridge is `DaemonCompanionOwnerBridge`, which calls the daemon's typed `resolveCompanionOwner`.
The daemon accepts the call only from the primary session and only while a companion session is
attached. It opens `BRIDGE_AUTHORITY` in user 0 and calls `resolveOwner` with the owner extras. The
companion App's provider resolves the owner through its `ConnectionOwners` in the main user and
returns `BRIDGE_REPLY_OWNER` when a package is known.

- `resolveCompanionOwner` returns `null` for an invalid address or port, an unavailable companion, a
  provider failure or an unknown owner. It never falls back to the managed user's resolution.
- `BridgeProvider.resolveOwner` returns an empty bundle for a missing/malformed extra, an invalid
  address or a failed lookup; the owner key is present only for a non-blank package.
- A missing bridge, an unknown package, a refusal, a missing companion session, a failure or a
  timeout is unknown.
- The App's `DaemonClient` bounds the synchronous call to 5 s; a timeout disables later lookups for
  the process.

The provider's `ConnectionOwners` is lazily created once per provider process and used for every
lookup; package changes drop its uid-name cache. The daemon does not cache the answer.

## Upgrade notes

- AIDL transaction order is append-only. Add a method at the end; do not reuse or renumber an
  existing transaction.
- Bridge attach keys and reply keys are a frozen set verified by both sides. Adding a required key
  requires the App and daemon in the same release; a missing required key fails the attach with
  `PROTOCOL` or `SecurityException`.
- The bridge attach's `protocolVersion` and `system.hello`'s `protocolVersion` compare with
  `Endpoints.PROTOCOL_VERSION`; keep them in step with the protocol table.
- `openTaskSnapshot`/`takeCompanionTun` carry descriptors in the transaction, so their array has
  exactly one element. Changing this breaks the remote side.
- The daemon closes received descriptors after the handler; the App closes its own copy. A method
  that retains a descriptor must hand it to a long-lived owner (`LogStreams`, `CompanionTun`) before
  returning.
- A new generic method must be registered on the daemon, added to `Methods`, given an App
  serializer, and classified in `MutatingMethods` when it writes state. A fixed-target companion
  method must also be added to the companion-only set so the primary is refused; a typed method
  needs a role check on both ends.
- The companion allowlist, the companion-only set and the typed-method role matrix are security
  boundaries; widening either changes the trust model of the companion session. The fixed
  `dock.open` call is companion-only and non-exclusive; `system.startActivity` is the primary's
  generic exclusive action.

## Code paths

| Path | Role |
| --- | --- |
| `app/.../BridgeProvider.kt` | Exported provider, attach reply, owner resolution |
| `app/.../DaemonRegistry.kt` | Current daemon binder, death handling, listeners |
| `app/.../DaemonClient.kt` | RPC calls, timeouts, descriptor close, TUN/owner/snapshot calls |
| `app/.../DaemonCompanionTunChannel.kt`, `DaemonCompanionOwnerBridge.kt` | Channel implementations |
| `daemon/.../AppBridge.kt` | Attach loop, announce, reply validation |
| `daemon/.../AppBridgeTargets.kt` | Primary/companion provider and expected users |
| `daemon/.../DaemonServer.kt` | Dispatch, gate, typed methods, descriptor close |
| `daemon/.../SessionAccess.kt`, `CompanionMethods.kt` | Role resolution and allowlist |
| `daemon/.../CompanionTun.kt`, `CompanionOwnerLookup.kt` | TUN store, owner lookup |
| `bridge/.../IDaemonService.aidl`, `IDaemonCallback.aidl` | Binder contract |
