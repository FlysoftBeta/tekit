# Bridge implementation

Daemon attaches separately to Primary and Companion to serve App RPC. Primary and Companion communicate directly through two Android URI grants. Status sharing reads Primary's saved preferences. The VPN session carries live core status, a TUN descriptor and connection owner lookups. Each grant has its own lifetime and both channels work without Daemon. [Glossary](../glossary.md) · [Bridge primitive](../primitives/10-bridge.md)

## App–Daemon attachment

Daemon opens the App's `BRIDGE_AUTHORITY` with `IActivityManager.getContentProviderExternal` in the target Managed Profile for Primary and in Main User (user 0) for Companion. It publishes the resulting `AppSession` as `session` or `companionSession`, respectively. The first valid Primary session establishes package, installer and Ensure resources, completes `firstSession` and starts the Companion loop. Each loop retries unsuccessful attaches every second and reconnects when its Provider Binder dies. [AppBridge](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt) · [AppBridgeTargets](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeTargets.kt) · [DaemonRuntime](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt)

### Attach request and reply

`BridgeProvider` accepts the synchronous `attach` call from Binder UID `SYSTEM_UID`. The request carries the `daemon` Binder for `IDaemonService`, a positive `pid`, the `uid` and the Daemon build's `versionCode`. The PID and UID must match the actual caller. The Provider checks the running APK against the installed APK. If the Daemon version is missing or differs, the reply contains only the App's `versionCode`. A full attachment requires an assembled runtime. Primary must be in the selected work profile and retain management authority. Companion must be in Main User with [management authority](app.md#management-checks) and access to local VPN policy. The Provider checks runtime eligibility before and after obtaining the APK digest. [BridgeProvider](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt) · [DaemonAttachAccess](../../app/src/main/kotlin/app/tekit/ipc/DaemonAttachAccess.kt) · [Bridge identifiers](protocol.md#bridge-标识)

| Reply fields | Value |
| --- | --- |
| `packageManager`, `packageInstaller` | `IPackageManager` and `IPackageInstaller` Binders |
| `windowManager`, `activityTaskManager`, `usageStatsManager` | Binders for `window`, `activity_task` and `usagestats`. `activityTaskManager` is optional on Android 9. |
| `appUid`, `userId` | App UID and Android user ID, as integers |
| `packageName`, `sourceDir`, `processSourceDir` | Package and installed APK path, plus the running APK path captured when the Provider was created |
| `versionCode`, `versionName` | App process build code and installed version name |
| `signature`, `md5`, `size` | Certificate MD5, installed APK MD5 and APK size in bytes |

The Provider caches the APK digest by path and size in its process. Daemon checks `versionCode` against its build before reading the rest of the reply, then checks that `appUid` is nonnegative, `userId` matches the expected user and the running and installed APK paths agree. A malformed or mismatched reply fails with `PROTOCOL` and the connection loop retries. The loop publishes only a validated session.

During instance handoff, `AppBridge.announce` offers the Binder to Primary before Daemon acquires the instance lock. It retries at 200 ms intervals within a 30-second window and returns `ANSWERED`, `PERSISTENT` or `NO_ANSWER`. If Primary is still running a replaced APK, the announcement can end a nonpersistent process once and retry. Daemon handles persistent process recovery after taking the lock. [Daemon instance handoff](daemon.md)

### App-side Binder replacement

`DaemonRegistry` selects the most recently attached Binder and falls back to the most recent surviving Binder if it dies. Each selection gets a new generation, including duplicate attaches and restoration of a previously selected Binder. Death of a superseded Binder leaves the current selection in place. Death of the last Binder reports disconnection. Primary opens business RPC after completing its handshake for the selected attachment. Companion uses its own attachment for the fixed Primary Dock entry. [DaemonRegistry](../../app/src/main/kotlin/app/tekit/ipc/DaemonRegistry.kt) · [Primary handshake](app.md#daemon-握手与-companion-设置)

### RPC and descriptor ownership

Daemon assigns the caller role by matching the actual Binder UID to exactly one published session. A UID matching both or neither receives `PERMISSION_DENIED`. Primary can call every generic method except the Companion-only `dock.open`. Companion can call `system.hello`, `system.status` and `dock.open`, and file calls require Primary. Companion retries `dock.open` within a bounded window for `UNAVAILABLE`, `DISCONNECTED` or `PERMISSION_DENIED`. Each attempt must pass the same role and fixed target checks. [SessionAccess](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) · [RPC methods and frames](protocol.md)

The generic dispatcher waits up to 20 seconds for the first Primary session, validates the role, method and descriptors, and waits up to five seconds for exclusivity when required. Failure to acquire exclusivity returns `UNAVAILABLE`. The dispatcher parses parameters, runs the handler, closes the received descriptors and sends the callback. The App closes its own copies when the call ends. [DaemonServer](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt)

`DaemonClient` uses `WireJson` and checks the selected attachment generation before sending and when receiving a reply. It delivers at most one result. A dead Binder or superseded attachment reports `DISCONNECTED`, even if Daemon has already performed the operation. A generic call defaults to a 30-second response deadline and reports `TIMEOUT` on expiry. Daemon failure frames retain their error code. [DaemonClient](../../app/src/main/kotlin/app/tekit/ipc/DaemonClient.kt)

`IDaemonService` declares transactions in the following order. Typed methods check the caller role directly. [IDaemonService](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl) · [IDaemonCallback](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl)

| Transaction | Reply and authorization |
| --- | --- |
| `oneway call(method, paramsJson, callback)` | One callback frame, subject to method permissions |
| `oneway callWithFile(method, paramsJson, in fd, callback)` | One callback frame, Primary |
| `oneway callWithFiles(method, paramsJson, in fd[], callback)` | One callback frame, Primary |
| `String openTaskSnapshot(taskId, out fd[1])` | Synchronous frame and returned descriptor, Primary |
| `oneway startLogStream(in fd, callback)` | Completion frame for ongoing logcat, Primary |
| `oneway startDmesgStream(in fd, callback)` | Completion frame for one dmesg snapshot, Primary |
| `oneway startLogcatDump(in fd, callback)` | Completion frame for one logcat dump, Primary |

`IDaemonCallback.onFrame(frame)` sends a `response` or `failure` as a one-way callback. Daemon discards calls with missing callbacks and closes any received descriptors. Log streams own and close the Daemon sink after accepting the call and send the completion frame after the child exits. The App closes its sink copy when the Binder call returns. [LogStreams](../../daemon/src/main/kotlin/app/tekit/daemon/LogStreams.kt)

A task snapshot succeeds with frame ID `0` and a `null` result. A worker writes a JPEG at quality 85 to the pipe. A missing snapshot returns `NOT_FOUND`. Primary shares a snapshot worker across Dock sessions and disables snapshot reads for that process if a call times out after three seconds. Dock owns the descriptor from a successful current reply. The client closes descriptors from unusable, stale or late replies, including replies after interruption. [SystemTasks](../../daemon/src/main/kotlin/app/tekit/daemon/SystemTasks.kt) · [DaemonClient](../../app/src/main/kotlin/app/tekit/ipc/DaemonClient.kt)

Append new Daemon transactions to the end of the AIDL interface and keep the one-element descriptor array for synchronous replies. Update both ends of the attach, RPC and AIDL contracts together in the same APK. A new generic method needs a `Methods` entry, serializers and a handler. Register methods that require exclusivity in `MutatingMethods`.

<a id="cross-profile-handoff"></a>

## Cross-profile handoff

The **Connect Companion** (连接 Companion) action on Primary's Network page first establishes status sharing or reuses an active status grant. `PrimaryCompanionConnection` checks the selected work profile, Primary management authority and a disconnected VPN session before each handoff. `ProfileStatusSharingActivity` checks the grant in `:status_sharing` and reports success for a new grant only after matching the Android result to the outstanding request and verifying persisted read access. The Settings launcher waits for its window to resume before requesting VPN authorization. It keeps the action busy until the VPN receiver returns, and the live VPN session supplies connection status. Canceling status sharing ends the action. A VPN handoff failure leaves an accepted status grant available for the next attempt. [PrimaryCompanionConnection](../../app/src/main/kotlin/app/tekit/primary/PrimaryCompanionConnection.kt) · [ProfileStatusSharingActivity](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusSharingActivity.kt) · [Settings launcher](../../app/src/main/kotlin/app/tekit/ui/CompanionConnectionLauncher.kt)

Each channel has its own Managed Profile to Main User Intent filter, receiving Activity and persistable read grant. [Primary’s grant launcher](../../app/src/main/kotlin/app/tekit/primary/CompanionGrantIntent.kt) disables the local receiver in the Managed Profile and checks that only Android’s system parent-profile forwarder matches the Intent. Missing, ambiguous or unexpected matches stop the handoff. Both receivers require the signature permission `app.tekit.permission.CROSS_PROFILE_BRIDGE` and reject extra ClipData or an Intent selector. Companion validates and accepts each grant on arrival. The combined action returns to Primary's Network page. The separate **Start sharing** (开始共享) action opens the status sharing page in Companion on success. VPN startup follows the saved switch and Android's local policy. [Receiver declarations](../../app/src/main/AndroidManifest.xml) · [Network UI](ui.md#network-ui) · [Status sharing UI](ui.md#profile-status-sharing-ui)

<a id="profile-status-sharing"></a>

## Status sharing

### Grant and authorization

Primary sends `app.tekit.status.AUTHORIZE_COMPANION` with a read grant for exactly `content://<profileUser>@app.tekit.status-sharing/preferences/<profileUser>/<uuid>`. Companion checks the calling component, source profile, local management authority, grant flags and URI before persisting the grant and querying Primary. Primary confirms a new grant only after reading the saved preferences. Companion requires one valid preference row and the matching reader Binder before it accepts the grant. Both switches may be off. Companion checks cancellation when it finishes validating the persisted grant. Cancellation during validation or an empty or malformed reply ends the handoff and Companion releases the new grant. A temporary read failure on an established grant leaves that grant available for retry. An outstanding request expires after two minutes. Primary cleans up an unconfirmed request when its matching Activity result arrives. Companion retains acceptance across rotation in a ViewModel and cancels it if management access is lost. [PrimaryStatusSharing](../../app/src/main/kotlin/app/tekit/sharing/PrimaryStatusSharing.kt) · [CompanionStatusSharing](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusSharing.kt) · [Status grant receiver](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAuthorizationActivity.kt)

Primary shares and serves preferences only for the selected work profile. Companion accepts and reads only from that profile. An unreadable, malformed or changed pointer closes the Primary page and hides Companion's values. Companion can revoke a grant while the source profile is unavailable. Restoring the selection lets both sides reuse a valid grant. [Work profile pointer](protocol.md#工作资料指针) · [ProfileStatusAccess](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAccess.kt)

### Read-only Binder

Companion's first query to Primary's unexported `ProfileStatusProvider` uses the exact granted URI, a null projection and no selection. The cursor extras carry `IPrimaryStatusReader` under `app.tekit.status.reader`. Companion closes the cursor and uses `readPreferences()` for subsequent reads. The endpoint binds the original URI and caller UID. Primary checks the actual caller and verifies the Main User package and app ID, profile selection, management authority, unlock state and exact Android URI grant before and after reading the saved values. Companion rechecks its own authority, profile and persisted grant around the read. [ProfileStatusProvider](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusProvider.kt) · [IPrimaryStatusReader](../../app/src/main/aidl/app/tekit/sharing/IPrimaryStatusReader.aidl)

The cursor contains one row and the Binder reply contains a `long[]` of two elements in the same order. Temporary record unavailability produces an empty cursor with the endpoint or an empty array from the Binder. [Preference record](state.md#shared-preference-record) · [ProfileStatusContract](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusContract.kt)

| Field | Value | Saved source |
| --- | --- | --- |
| `auto_activation_preference` | `0` or `1` | `config.autoActivation` |
| `vpn_switch_preference` | `0` or `1` | `vpnWanted` |

The foreground page and local Provider keep separate readers. Both fetch fresh values on each request and discard their cached Binder when a read fails. A `DeadObjectException` triggers one new query to the same authorized URI during that read. The foreground page observes the full grant URI. Primary notifies the parent path `content://app.tekit.status-sharing/preferences/<profileUser>` on either preference change. If a notification arrives during a foreground read, Companion discards the outdated reply, hides the values and reads again immediately. Periodic checks cover missed notifications and grant revocation. A paused or locked profile, lost endpoint or invalid reply makes the preferences unavailable. A missing URI or persisted grant calls for setup. [CompanionStatusReader](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusReader.kt) · [CompanionStatusReadSession](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusReadSession.kt)

<a id="automatic-activation-preference-read"></a>

### Automatic Activation preference read

Once Companion confirms Daemon absence, its activation worker calls `readSharedPrimaryPreferences(context)`. The local `ProfileStatusProvider` in `:status_sharing` accepts the call only from Companion's own UID and package and serializes background reads through its reader. An automatic attempt requires an explicit enabled value from the fresh, authorized read. This uses the existing status grant without opening the foreground page. [Automatic Activation](app.md#automatic-activation) · [ProfileStatusProvider](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusProvider.kt)

### Revocation

Each side keeps its grant record in device-protected `status-sharing` SharedPreferences. Primary clears confirmation and the request deadline before revoking the Android URI permission. Companion moves the URI to a pending release record before releasing the persisted read permission. Each side can retry permission release using the retained record if it fails. Revocation blocks reads through existing Binder references and applies independently of the VPN session. [PrimaryStatusSharing](../../app/src/main/kotlin/app/tekit/sharing/PrimaryStatusSharing.kt) · [CompanionStatusSharing](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusSharing.kt)

<a id="跨资料-vpn-会话"></a>

## Cross-profile VPN session

### Grant and endpoint exchange

The [VPN session](../../vpn/src/main/kotlin/app/tekit/vpn/CrossProfileVpnSession.kt) supplies the qualified URI when the selected profile and Main User are available. Primary sends `app.tekit.vpn.AUTHORIZE_COMPANION` with a read grant for exactly `content://<profileUser>@app.tekit.vpn-session/connect/<profileUser>`. Companion checks the Intent and source profile, verifies its local management authority before taking the grant and again before saving the source user, and releases a newly acquired grant if it cannot save the record. The receiving Activity has up to 10 seconds to persist the grant and confirm the live session. Both sides use the current work profile pointer and check profile availability. If the selected profile changes or becomes unavailable, the session closes. Companion can reconnect with the same valid grant when the source profile becomes available and selected again. [VPN authorization](../../app/src/main/kotlin/app/tekit/vpn/CompanionVpnAuthorization.kt) · [VPN grant receiver](../../app/src/main/kotlin/app/tekit/vpn/CrossProfileVpnAuthorizationActivity.kt)

Companion calls `connect-vpn-session` on the granted URI's unexported Provider with a UUID nonce and its Binder in `endpoint`. Primary checks the caller package, Binder UID, user and persisted read grant. It exchanges endpoints with `authenticate(nonce, primary)`, checks `isActive(nonce)` and returns the nonce in `proof`. Companion checks the proof and reads authenticated Primary status before publishing `Connected`. Each side checks its own management authority along with the peer user, app ID and grant before serving endpoint calls. A failed authority check denies access and the session drops the peer. The persisted grant remains available for reconnection after authority returns. Both sides monitor Binder death. They check or refresh the session every two seconds, and Companion expires it six seconds after its last valid response. [CrossProfileVpnProvider](../../vpn/src/main/kotlin/app/tekit/vpn/CrossProfileVpnProvider.kt) · [CrossProfileVpnSession](../../vpn/src/main/kotlin/app/tekit/vpn/CrossProfileVpnSession.kt)

| Endpoint and method | Result |
| --- | --- |
| `IPrimaryVpnEndpoint.status(nonce)` | `coreTun` is `stopped`, `ready` or the current session's mounted token. `vpnWanted` is `1`, `0` or `-1` for unknown. |
| `ICompanionVpnEndpoint.authenticate(nonce, primary)` and `isActive(nonce)` | Endpoint exchange and liveness for the nonce |
| `ICompanionVpnEndpoint.take(out String[] token)` | A TUN descriptor copy and its token in a one-element array |
| `ICompanionVpnEndpoint.resolve(protocol, source, sourcePort, target, targetPort)` | Main User package name or `null` for a TCP or UDP connection with IPv4 or IPv6 address bytes |

[IPrimaryVpnEndpoint](../../vpn/src/main/aidl/app/tekit/vpn/IPrimaryVpnEndpoint.aidl) · [ICompanionVpnEndpoint](../../vpn/src/main/aidl/app/tekit/vpn/ICompanionVpnEndpoint.aidl)

### Descriptor ownership and disconnection

Companion's VPN service owns the original TUN. The session owns a published copy identified by a token formed from the session nonce and TUN UUID. Publishing the same token reuses the retained copy. Replacing or withdrawing the token closes that copy. Session loss, a stopped core or an inactive VPN switch clears the publication. Primary's service closes any received copy it has yet to mount. The native listener owns the descriptor after transfer. Main User owner lookups require a published TUN lease for the current session. [VPN runtime](vpn-runtime.md)

Primary disconnects by revoking the VPN URI grant. Companion disconnects by releasing its persisted read permission and clearing the saved source user. Either action closes the VPN session independently of status sharing. [CrossProfileVpnSession](../../vpn/src/main/kotlin/app/tekit/vpn/CrossProfileVpnSession.kt)
