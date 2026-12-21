# Bridge implementation

Daemon attaches separately to Primary and Companion to serve App RPC. Companion uses Android's persisted URI permission to obtain a Binder from Primary. That connection carries saved preferences, the Dock command, live core status, a TUN descriptor and connection owner lookups. The Companion connection operates independently of Daemon. [Glossary](../glossary.md) · [Bridge primitive](../primitives/10-bridge.md)

## App–Daemon attachment

Each `AppBridge` has one Android user ID. Daemon uses it to open `BRIDGE_AUTHORITY` through `IActivityManager.getContentProviderExternal` and to check both the reply's user ID and the user portion of its App UID. [AppBridge](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt) · [AppBridgeTargets](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeTargets.kt)

| App | Android user | Published session |
| --- | --- | --- |
| Primary | Selected Managed Profile | `primaryBinding.session`, exposed as `primarySession` |
| Companion | Main User (user 0) | `companionSession` |

[`DaemonAppSessions`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonAppSessions.kt) publishes the Primary binding before releasing waiting RPCs and starting the Companion loop. Each bridge retries unsuccessful attaches every second and reconnects when its Provider Binder dies. Withdrawing Companion's session leaves Primary's binding in place. [Runtime and exit hooks](daemon.md#app-sessions-and-main-user-scope)

### Attach request and reply

`BridgeProvider` accepts the synchronous `attach` call from Binder UID `SYSTEM_UID`. The request carries the `daemon` Binder for `IDaemonService`, a positive `pid`, the `uid` and the Daemon build's `productVersion`. The PID and UID must match the actual caller. The Provider checks the running APK against the installed APK. If the Daemon product version is missing or differs, the reply contains only the App's `productVersion`. A full attachment requires an assembled runtime. Primary must be in the selected work profile and retain management authority. Companion must be in Main User with [management authority](app.md#management-checks) and access to local VPN policy. The Provider checks runtime eligibility before and after obtaining the APK digest. [BridgeProvider](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt) · [DaemonAttachAccess](../../app/src/main/kotlin/app/tekit/ipc/DaemonAttachAccess.kt) · [Bridge identifiers](protocol.md#bridge-标识)

| Reply fields | Value |
| --- | --- |
| `packageManager`, `packageInstaller` | `IPackageManager` and `IPackageInstaller` Binders |
| `windowManager`, `activityTaskManager`, `usageStatsManager` | Binders for `window`, `activity_task` and `usagestats`. `activityTaskManager` is optional on Android 9. |
| `appUid`, `userId` | App UID and Android user ID, as integers |
| `packageName`, `sourceDir`, `processSourceDir` | Package and installed APK path, plus the running APK path captured when the Provider was created |
| `productVersion` | App process's compiled product version |
| `versionCode`, `versionName` | App's fixed Android package version metadata |
| `signature`, `md5`, `size` | Certificate MD5, installed APK MD5 and APK size in bytes |

The Provider caches the APK digest by path and size in its process. Daemon checks `productVersion` and the fixed Android `versionCode` first. The reply must identify `app.tekit` with Android version name `tekit`. The reported `userId` and the user portion of `appUid` must both match the requested Android user, and the app ID must be in Android's regular application range. Daemon checks these fields and the running and installed APK paths before converting service Binders. A malformed or mismatched reply fails with `PROTOCOL` and the connection loop retries. The loop publishes only a validated session.

During instance handoff, `AppBridge.announce` offers the Binder to Primary before Daemon acquires the instance lock. It retries at 200 ms intervals within a 30-second window and returns `ANSWERED`, `PERSISTENT` or `NO_ANSWER`. If Primary is still running a replaced APK, the announcement can end a nonpersistent process once and retry. Daemon handles persistent process recovery after taking the lock. [Daemon instance handoff](daemon.md)

### App-side Binder replacement

`DaemonRegistry` selects the most recently attached Binder and falls back to the most recent surviving Binder if it dies. Each selection gets a new generation, including duplicate attaches and restoration of a previously selected Binder. Death of a superseded Binder leaves the current selection in place. Death of the last Binder reports disconnection. Primary opens business RPC after completing its handshake for the selected attachment. [DaemonRegistry](../../app/src/main/kotlin/app/tekit/ipc/DaemonRegistry.kt) · [Primary handshake](app.md#daemon-握手与-companion-设置)

If the local role loses management authority, the registry clears both the current Binder and all fallback Binders. The attachment flow reports disconnection. The registry rejects an attach that began before this loss, even if the Binder finishes linking afterward. Local withdrawal leaves the Daemon process alone and sends no Binder death event to automatic Activation.

### RPC and descriptor ownership

Daemon assigns the caller role by matching the actual Binder UID to exactly one published session. A UID matching both or neither receives `PERMISSION_DENIED`. Primary can call every registered generic method. Companion can call only `system.hello` and `system.status` through `call`. File calls require Primary. [SessionAccess](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) · [RPC methods and frames](protocol.md)

The generic dispatcher waits up to 20 seconds for the first Primary session, validates the role, method and descriptors, and waits up to five seconds for exclusivity when required. Failure to acquire exclusivity returns `UNAVAILABLE`. Once the gate opens, the same UID must still identify the original attachment and role. A replacement with the same UID also invalidates a queued call. The dispatcher parses parameters and runs the handler. The server closes received descriptors before sending the callback. The App closes its own copies when the call ends. [DaemonServer](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt)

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

Foreground setup and **Connect Companion** (连接 Companion) on Primary's Network page both launch `PrimaryConnectionActivity`. It checks Primary's management access and prepares one grant when the selected work profile has no active connection. `CompanionGrantIntent` disables the local receiver in the Managed Profile and requires exactly one match for the Intent, Android's system parent-profile forwarder. The forwarded action is `app.tekit.status.AUTHORIZE_COMPANION`, and its data grants persistable read access to exactly `content://<profileUser>@app.tekit.status-sharing/preferences/<profileUser>/<uuid>`. [Network UI](ui.md#network-ui) · [Cross-profile Intent contract](../../app/src/main/kotlin/app/tekit/sharing/CompanionGrantIntent.kt) · [Primary entry point](../../app/src/main/kotlin/app/tekit/sharing/PrimaryConnectionActivity.kt)

<a id="grant-and-authorization"></a>

Companion receives the Intent in `ProfileStatusAuthorizationActivity`, protected by the signature permission `app.tekit.permission.CROSS_PROFILE_BRIDGE`. The shared Intent parser checks the calling component, selected source profile, local management authority, exact URI, live read permission, grant flags and handoff deadline. It rejects write and prefix grants, extra ClipData and Intent selectors. Companion persists the permission and queries Primary. Primary confirms the pending grant and returns its bridge Binder only when the saved product record is available. Companion checks the Binder interface before accepting the grant. [Receiver declaration](../../app/src/main/AndroidManifest.xml) · [Grant receiver](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAuthorizationActivity.kt) · [Primary grant](../../app/src/main/kotlin/app/tekit/sharing/PrimaryStatusSharing.kt) · [Companion grant](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusSharing.kt)

Primary's [connection ViewModel](../../app/src/main/kotlin/app/tekit/sharing/PrimaryConnectionViewModel.kt) retains the user's request during preparation, Android's handoff and result verification. After window recreation, the resumed window can launch a prepared Intent once or wait for the existing request. Primary matches the Android result to the request code and verifies the original token against the persisted grant before returning success. A new connection cannot satisfy an earlier request.

Primary sets one two-minute deadline for the pending grant, the handoff and the Android result. The Intent carries the deadline in `app.tekit.status.pairing_deadline` as wall-clock milliseconds. Both windows keep the original deadline across rotation. Companion rejects a missing or expired deadline and cancels acceptance on loss of management access.

Companion waits for the initial Provider query only until that deadline. If the query stalls, Companion can release the pending grant and finish the handoff while Android completes the call. A late reply cannot accept the grant or clear a newer request. Primary rejects late launches and results and discards only the matching unconfirmed request. A confirmed grant has its own lifetime.

The first sync uses the Binder returned by that query. The connection publishes preferences only after a valid sync reply. If the connection ends, Companion can query Primary again using the persisted URI. [Endpoint exchange](#grant-and-endpoint-exchange) · [Recovery](#revocation)

<a id="profile-status-sharing"></a>
<a id="status-sharing"></a>
<a id="read-only-binder"></a>

## Primary bridge and shared preferences

The page, receiver, Provider and live connection run in each user's main App process. Companion queries the exact granted URI with a null projection and no selection. The unexported `ProfileStatusProvider` returns `IPrimaryBridge` in cursor extras under `app.tekit.status.reader`. Companion closes the cursor and uses the Binder for subsequent exchanges. Primary binds the endpoint to the original URI and caller UID and validates the Main User package and app ID, selected profile, local authority, unlock state, and exact persisted read grant. Companion checks its own authority, selected source and permission before it uses the connection. [Provider](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusProvider.kt) · [IPrimaryBridge](../../app/src/main/aidl/app/tekit/sharing/IPrimaryBridge.aidl) · [Profile access](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAccess.kt)

The cursor has no data rows. `sync(nonce, companion, accessibilityConnected)` carries a two-element `long[]` from Primary's published product record in its `preferences` field. `IPrimaryBridge.readPreferences(nonce)` reads the same values for the current live Companion endpoint. A missing or stale nonce or an unavailable record returns an empty array. A rejected caller or URI grant can raise `SecurityException`. [Preference record](state.md#shared-preference-record) · [Preference encoding](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusContract.kt)

| Array index | Value | Saved source |
| --- | --- | --- |
| 0 | `0` or `1` | `config.autoActivation` |
| 1 | `0` or `1` | `vpnWanted` |

Each runtime owns one `statusSharing` instance for its Android user. On Primary, the Provider, connection monitor and Settings use the same outgoing grant record and lock. On Companion, the receiving Activity, connection monitor and connection page use the same incoming grant record and pending request. The monitor waits for the verified endpoint selection before starting the first sync. An accepted URI wakes the monitor immediately, including when a new URI replaces another one. On process start, the monitor checks any stored URI immediately. Each sync independently verifies access.

`CompanionRuntime.livePrimaryPreferences` exposes the authenticated sync reply as a `StateFlow<SharedPrimaryPreferences?>` shared by its preference display, automatic Activation, forwarding and Dock eligibility. Connection loss clears the snapshot and stops forwarding. [Live preferences](../../app/src/main/kotlin/app/tekit/sharing/LivePrimaryPreferences.kt) · [VPN behavior on connection loss](vpn-runtime.md#switch-and-per-user-policy)

<a id="automatic-activation-preference-read"></a>

### Fresh preference reads for automatic Activation

Companion requires `autoActivation=true` in the live snapshot before checking for Daemon absence. After confirming absence, it asks the same connection for a fresh `readPreferences(nonce)` and requires that reply to confirm the enabled value. It checks the connection, the live snapshot, the Main User mirror and the current activation prerequisites at dispatch. A failed, denied, empty or malformed read ends the action. If the connection that issued the read is still current, Companion closes it and clears its snapshot. [Automatic Activation](app.md#automatic-activation)

### Dock command

Companion checks its live preference snapshot, local management access and URI grant before sending one `IPrimaryBridge.openDock(String nonce)` call. Primary verifies the caller, selected profile, management authority, confirmed grant, saved preferences and live session nonce. The Binder endpoint passes the verified request to Primary. Primary requires a confirmed Companion installation and Home mode. `PrimaryUx` launches the local `DockActivity` with `ACTION_ASSIST`. [Provider](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusProvider.kt) · [Dock entry](ui.md#open-dock-from-assistant)

A `true` reply confirms dispatch. A `false` reply leaves the session intact, for example when Home mode is off. If the Binder transaction fails or Primary throws `SecurityException`, Companion closes the calling session immediately, clears its live preferences and releases its TUN publication. A replacement session keeps its own preferences and TUN. Companion never repeats the command on the replacement. [Live preferences](../../app/src/main/kotlin/app/tekit/sharing/LivePrimaryPreferences.kt)

<a id="revocation"></a>

### Revocation and recovery

Each side keeps its grant record in device-protected `status-sharing` SharedPreferences. Primary clears confirmation and the request deadline, then withdraws the matching live session before revoking the URI permission. This clears Companion's reported accessibility binding and the session ID used by the VPN. Primary retains the installation record.

Companion moves the URI to `incoming_revoking` and clears its live snapshot before releasing the persisted permission. If the process stops during cleanup, the next valid handoff for a different URI finishes that release first. Companion checks the selected profile, management authority, read permission and deadline again before saving the new URI. A failed release leaves the handoff disconnected. [CompanionStatusSharing](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusSharing.kt)

The persisted URI can open the bridge again after process death or when the selected profile and management authority return. Both app processes must have started with valid local roles. Restoring the pointer lets an existing Primary serve requests again. A process that started with `UNSUPPORTED` has no runtime and shows reinstall guidance. To resume using Primary's preferences, Companion must sync successfully on the new connection.

While the profile is locked, paused, or no longer selected, Companion treats its preferences as unavailable. Companion can release its saved grant while the source profile is unavailable. If Primary revokes access, Companion clears its saved URI once both users are available and Android confirms the persisted read permission is gone. While the connection page is visible and waiting for a snapshot, it checks the local permission once per second until a snapshot arrives or Android reports that access has ended. [Work profile pointer](protocol.md#工作资料指针)

<a id="跨资料-vpn-会话"></a>

## Preference sync and VPN forwarding

<a id="grant-and-endpoint-exchange"></a>

### Endpoint exchange

Companion calls `IPrimaryBridge.sync(nonce, companion, accessibilityConnected)` with a session UUID, its reverse `ICompanionEndpoint` Binder and the current binding state of its accessibility service. Primary checks the caller and grant, then calls the reverse endpoint's `isActive(nonce)` outside the grant lock. After the callback, Primary checks the same grant, reads the latest published preferences and accepts the peer under the grant lock. A save during the callback takes effect in that reply. A disconnect during the callback prevents the pending sync from publishing a session or returning preferences. [Provider](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusProvider.kt) · [Primary grant](../../app/src/main/kotlin/app/tekit/sharing/PrimaryStatusSharing.kt)

Primary keeps the binding observation in memory with the live peer. A refresh can update the observation without changing the peer ID. Disconnecting clears both values together. A missing session leaves the binding unknown. The setting saved in Android and the binding reported by Companion can differ.

A successful exchange establishes the live connection even with the saved VPN switch off. The reply is a `Bundle` with the preference snapshot and core TUN status. Each side validates its peer user and app ID, local authority and grant before serving endpoint calls. Both monitor Binder death. [Primary endpoint](../../app/src/main/kotlin/app/tekit/sharing/PrimaryProfileConnection.kt) · [Companion endpoint](../../app/src/main/kotlin/app/tekit/sharing/CompanionProfileConnection.kt) · [Reverse interface](../../app/src/main/aidl/app/tekit/sharing/ICompanionEndpoint.aidl)

Dock, automatic Activation and forwarding share one connection. Each side starts a six-second deadline when it opens its endpoint and renews it on a successful sync. Each operation checks freshness before using the peer. The monitors check local expiry every two seconds, independently of calls to Android to verify the URI grant. A stalled permission check cannot keep an expired peer, its accessibility status or its preference snapshot live.

On Companion, [`PrimaryPreferenceSync`](../../app/src/main/kotlin/app/tekit/sharing/LivePrimaryPreferences.kt) selects one connection under the grant check. The connection owns its Binder death notification, reverse endpoint and Main User TUN publication. `Connection.sync()` samples the service binding through `CompanionRuntime`, checks URI access on both sides of the Binder call and validates the reply before publication. A valid sync applies the core TUN status before publishing the preferences from that reply. Revocation, expiry, Binder death or a failed preference read clears the matching connection and its snapshot together. Cleanup releases the detached endpoint's resources outside the connection lock. An old callback cannot remove a replacement, even when both connections use the same URI.

On local management loss, Primary detaches its peer and clears the live accessibility observation. Companion detaches its connection and clears its snapshot. Each side releases detached resources on its worker. Primary rejects pending binds that began before the loss. Companion rejects pending Provider results from that period. A valid persisted URI grant can support a fresh connection after the authority checks succeed.

Each attempt to open the Provider has a six-second deadline. Companion checks the grant and the deadline again before accepting the returned Binder. An expired query cannot replace the active connection. With a saved URI it can retry while an expired attempt finishes. Provider queries and syncs share a limit of two outstanding attempts. If both stall, Companion clears the expired snapshot and withdraws the published TUN, then waits for a slot before retrying. [Refresh scheduling](../../app/src/main/kotlin/app/tekit/sharing/LivePrimaryPreferences.kt)

| Endpoint and method | Result |
| --- | --- |
| `IPrimaryBridge.sync(nonce, companion, accessibilityConnected)` | `preferences` contains the same two-element `long[]` as `readPreferences(nonce)`. `coreTun` is `stopped`, `ready` or the current session's mounted token. |
| `ICompanionEndpoint.isActive(nonce)` | Whether the reverse endpoint is active for the session nonce. |
| `ICompanionEndpoint.take(out String[] token)` | A TUN descriptor copy and its token in a one-element array. |
| `ICompanionEndpoint.resolve(token, protocol, source, sourcePort, target, targetPort)` | Main User package name or `null` for a TCP or UDP connection with IPv4 or IPv6 address bytes. The token identifies the TUN mounted by Core. |

### Descriptor ownership and disconnection

Companion's VPN service owns the original TUN. The session owns a published copy identified by a token formed from the session nonce and TUN UUID. Publishing the same token reuses the retained copy. Replacing or withdrawing the token closes that copy. Connection loss, a stopped core or a saved off value clears the publication. Primary's service owns any received copy it has yet to mount. The native listener owns the descriptor after transfer.

Primary sends an owner lookup only when the mounted token belongs to the current Companion session. Companion checks the full token against its published TUN and discards the answer if the publication changes during the lookup. Primary accepts the answer only while the same peer and mounted token remain current. [VPN runtime](vpn-runtime.md)
