# daemon

Implementation contract for the `tekit-daemon` process: entry arguments, target validation, instance
lock and handoff, lifecycle gate, main-user scope, Ensure, display, system actions, boot steps and
handler registration. Platform constraints are in
[`primitives/05-state.md`](../primitives/05-state.md),
[`primitives/07-hidden-api.md`](../primitives/07-hidden-api.md),
[`primitives/09-system-context.md`](../primitives/09-system-context.md),
[`primitives/10-bridge.md`](../primitives/10-bridge.md) and
[`primitives/12-acl.md`](../primitives/12-acl.md). Device-only verification boundaries are in
[`architecture/limits.md`](../architecture/limits.md).

Code: [`DaemonMain.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt),
[`DaemonRuntime.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
[`DaemonTarget.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonTarget.kt),
[`DaemonLock.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt),
[`Handoff.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/Handoff.kt),
[`Lifecycle.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt),
[`MainScope.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt),
[`ensure/`](../../daemon/src/main/kotlin/app/tekit/daemon/ensure),
[`DisplayHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DisplayHandlers.kt),
[`SystemHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/SystemHandlers.kt),
[`CoreHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/CoreHandlers.kt),
[`BootCoordinator.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/BootCoordinator.kt). Wire
methods and descriptors are in [protocol.md](protocol.md) and [bridge.md](bridge.md); main-user
removal is in [removal.md](removal.md).

## Process entry and target

`DaemonMain.main` accepts exactly `boot <userId>` or `daemon <userId>`. A missing/extra argument, an
unknown mode, or a user id outside `1..MAX_USER_ID` exits with code 1. A valid run calls
`Os.setsid()`, prepares the main looper when needed, sets the process name to `tekit-daemon`, and
constructs `DaemonRuntime`.

`DaemonTarget.isValid(userId)` is `userId in 1..99999`. `DaemonRuntime.start` additionally runs
`requireManagedTarget`: it reads `ProfileDevices(system).profiles(0)` and requires an entry for
`targetUserId` whose `managed` flag is set. This check runs before package wrappers, Ensure, bridges
and handlers start. The main user is never a daemon target; a daemon instance serves a managed
profile and owns user 0 as a fixed secondary scope.

`DaemonRuntime.start` returns false when another instance stays in charge; `DaemonMain` exits 0
then. A lock that can be neither bound nor taken over throws; `DaemonMain` exits 1.

Start order:

1. validate the target and parse the entrypoint;
2. claim the instance lock or decide to leave/take over;
3. detach the process from its launcher cgroup (`CgroupDetach.detach("tekit-daemon")`, best effort);
4. create the system Context (`SystemContext.create()`), verify the managed target;
5. build `ProviderClient`, target `SettingsStore`, `MdmCatalog`, `HelperPolicyStore`, `AppOps`,
   `MainScope`, `SystemTasks`, `IflyLogin`;
6. create the coroutine scope, `Lifecycle`, `Handlers`/`FileHandlers`, `CompanionTun`, `LogStreams`,
   `CompanionOwnerLookup`, and `DaemonServer`;
7. register all method handlers;
8. create the primary and companion `AppBridge` instances, register exit hooks, acquire the lock and
   start serving the lock socket;
9. `lifecycle.startServing()`, rebuild a persistent App process if announced, and start the primary
   App bridge loop;
10. log the daemon name, version, mode, uid and target.

The primary bridge starts the companion bridge only after the primary session attaches. Sessions and
`AppSession` fields are in [bridge.md](bridge.md).

## Instance lock

The lock is the abstract socket `app.tekit.daemon`. `DaemonLock.acquire` binds it; a failed bind is
classified by probing the name: a live holder means `InUse`, and no answer means a real failure. The
holder serves one request per connection:

| Request byte | Value | Action |
| --- | --- | --- |
| `ATTACH_REQUEST` | `0x41` | call `onAttachRequested` (primary bridge reattach) |
| `YIELD_REQUEST` | `0x59` | call `onYieldRequested` |
| `VERSION_REQUEST` | `0x56` | write the holder's `DaemonVersion.code` as one big-endian int |
| `TARGET_REQUEST` | `0x55` | write the holder's `targetUserId` as one big-endian int |
| EOF | `-1` | no action |

The peer UID comes from `LocalSocket.peerCredentials`. A connection from UID 1000 or the currently
attached App UID may send attach; only UID 1000 may yield. Other UIDs and unknown request bytes are
logged and ignored. The request path is not a process-kill interface: only the holder's lifecycle
decides to stop.

`heldLockAction` for an already held lock:

| Starting mode | Holder condition | Action |
| --- | --- | --- |
| `daemon` | any | `TAKE_OVER` |
| `boot` | holder reports a different target, or no target | `TAKE_OVER` |
| `boot` | no holder version, or holder version < own version | `TAKE_OVER` |
| `boot` | same target and holder version >= own version | `REATTACH` |

`REATTACH` sends `requestAttach()` and exits 0 (`InstanceClaim.Leave`). `TAKE_OVER` first announces
the new binder to the App, then asks the holder to yield and binds the lock.

## Handoff and restart

`Handoff` runs one replacement at a time. A replacement is `ProcessBuilder(daemonProcessArguments(
targetUserId))` with `CLASSPATH = sourceDir` and inherited output; the argv is
`/system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain daemon
<userId>`. The holder keeps the lock and keeps serving while the child starts. The child asks for
the lock with `YIELD_REQUEST`; that request completes the handoff and is the only success signal. A
child that dies or stays silent leaves the holder serving. Concurrent restart callers share one
future.

- `restartFrom(sourceDir, targetUserId)` waits up to `Methods.RESTART_TIMEOUT_MS` (120 s). A blank
  source, a stopping lifecycle, spawn failure, or an unanswered handoff records `lastError` and
  returns false.
- `scheduleRestartFrom(sourceDir)` waits 500 ms, then restarts and schedules exit after the reply; a
  failed restart keeps the current instance serving.
- `system.restart` runs under the exclusive gate, requires an attached App with a non-blank
  `sourceDir`, restarts from that source directory, and on success schedules exit after the reply;
  on failure it returns `INTERNAL` and the instance keeps serving.
- `scheduleShutdown()` (used by `system.stop`) moves to `STOPPING` immediately, waits 500 ms, then
  shuts down.
- `scheduleExitAfterReply()` moves to `STOPPING`, waits 500 ms, then `lifecycle.stop()`.
- `DaemonRuntime.shutdown()` stops both bridges and the TUN, stops the main Ensure engine, closes
  the main display owner, stops the lifecycle and exits 0.

A new instance `takeOver` sequence: announce to the App (`ANSWERED`/`PERSISTENT`/`NO_ANSWER`), then
`DaemonLock.takeOver` (send yield, poll bind for up to 35 s). An `ANSWERED` App already holds the
new binder. `PERSISTENT` triggers a persistent-App rebuild after the lock is acquired.

## Lifecycle and the exclusive gate

`Lifecycle` owns `DaemonState` (`STARTING`, `SERVING`, `EXCLUSIVE`, `STOPPING`) and is the only exit
point.

- `startServing()` moves `STARTING -> SERVING`; repeated calls while serving are a no-op; a call from
  `EXCLUSIVE`/`STOPPING` is `UNAVAILABLE`.
- `exclusive(operation, timeoutMs)` requires `SERVING`, waits for a running exclusive operation up to
  the timeout, and moves to `EXCLUSIVE`. A timeout or a `STARTING`/`STOPPING` state is `UNAVAILABLE`.
  The dispatcher uses 5 s (`MutatingMethods.EXCLUSIVE_TIMEOUT_MS`).
- `Exclusive.close()` returns to `SERVING` only when the current operation name matches; it cannot
  revive a stopping instance.
- `beginStopping()` moves to `STOPPING` once and releases waiters; `stop()` begins stopping, runs
  exit hooks once, and exits 0. Each hook runs on a worker isolated by `runHook` and is bounded by
  10 s; a hook that times out is interrupted and its failure is logged. Later `stop()` callers
  return without re-running hooks.

Exit hooks registered by `DaemonRuntime`: stop the primary bridge, stop the companion bridge, close
the companion TUN, stop the main Ensure engine, and close the main display density owner.

## Sessions and handler registration

`onAppAttached(session)`:

- builds `Packages(session.packageManager, targetUserId)` and
  `Installer(packages, session.packageInstaller, targetUserId)` for the managed target;
- calls `mainScope.attach(session)` (main-user package/installer wrappers, Ensure engine creation);
- publishes `session`, completes `firstSession`, and starts the companion bridge.

`onAppDetached()` clears `session`, `packages`, `installer`, and detaches `mainScope`. A dead App
session is refused by the server because the UID does not match an attached session.

`onCompanionAttached(session)` publishes `companionSession` and calls
`BootCoordinator.onCompanionAttached(session)`. `onCompanionDetached` clears it.

Registered handlers at runtime construction, in order:

| Component | Methods / handlers |
| --- | --- |
| `MdmHandlers` | `ifly.login` |
| `MdmAppHandlers` | `mdm.apps`, `mdm.rowWrite`, `mdm.rowDelete` |
| `AppListHandlers` | `mdm.appListPlan`, `mdm.appListApply` (file handlers) |
| `InstallHandlers` | `mdm.install` (file handler) |
| `UpdateHandlers` | `update.install` (file handler) |
| `UninstallHandlers` | `mdm.uninstall` |
| `EnsureHandlers` | `system.permissions`, `system.policy`, `system.repair` |
| `VpnRestoreHandlers` | `vpn.restore` |
| `CompanionRemoveHandlers` | `companion.remove` |
| `ManagedProfileDeleteHandlers` | `managedProfile.delete` |
| `DisplayHandlers` | `display.baseline`, `display.try`, `display.confirm`, `display.cancel` |
| `TaskHandlers` | `tasks.recent`, `tasks.start`, `tasks.remove`, `usage.foreground` |
| `CoreHandlers` | `system.hello`, `system.status`, `system.stop`, `system.restart` |
| `SystemHandlers` | `system.startActivity`, `system.reboot` |

A handler failure is converted once by `Handlers`; `onUnexpected` records `lastError`. Typed AIDL
methods are registered on `DaemonServer`: task snapshots and log streams, companion TUN, and
connection-owner lookup. See [bridge.md](bridge.md).

## Main-user scope

`MainScope` is the single owner of the resources used for user 0:

| Resource | Construction | Lifecycle |
| --- | --- | --- |
| `settings` | `SettingsStore(providers, USER_ID)` at start | instance lifetime |
| `display` | `DisplayDensity({ (companionSession ?: session)?.windowManager }, USER_ID)` at start | closed on shutdown and exit |
| `packages` | `Packages(session.packageManager, USER_ID)` in `attach(primary session)` | cleared on primary detach |
| `installer` | `Installer(packages, session.packageInstaller, USER_ID)` in `attach` | cleared on primary detach |
| `ensureEngine` | `EnsureEngine(policyScope(), includeAssistant = false)` created once in `attach` | stopped/restarted by handlers and exit hooks |
| `appUid` | attached companion UID, else the main package lookup for `app.tekit` | computed on access |
| `baseline` | measured once by the companion attach or `display.baseline(measure=true)` | instance lifetime |

The Ensure `PolicyScope` uses the main `settings`, main packages, main `appUid`, the shared
device-wide `AppOps` and `HelperPolicyStore`. The main engine omits `AssistantEnsurer`;
`AutoActivationEnsurer` runs in its pass and writes the main-user mirror. Main-scope handlers use
`mainScope.settings`; no handler writes the target user's settings through the target-user
`SettingsStore` at the runtime root.

## Ensure

`EnsureEngine` reconciles one policy scope with one pass over the ensurers. A pass holds `passLock`;
`apply`, `repair` and `snapshot` take the same lock, so a policy change, a repair, the loop and a
snapshot never observe a half-applied pass. The policy is stored in memory and is null until the
first `system.policy`; a pass with no policy applies nothing. `start(scope)` runs a pass at once and
then every 10 s. `stop()` cancels and waits for an in-flight pass; it is idempotent and does not
clear the policy. `restart(scope)` revives a stopped loop.

Pass order (`ensureKinds(includeAssistant)`):

1. `ACCESSIBILITY`
2. `VPN_APP_OP`
3. `ALWAYS_ON_VPN`
4. `VPN_ICON`
5. `ASSISTANT` (only when `includeAssistant`; the main engine omits it)
6. `USB_DEBUGGING`
7. `BLUETOOTH`
8. `DOCUMENTS_UI`
9. `VPN_CONSENT`
10. `PERSISTENT_APPS`
11. `AUTO_ACTIVATION`

Each ensurer is wrapped by `GuardedEnsurer`: a `NOT_FOUND` or `IllegalArgumentException` is logged
as unavailable, other failures are logged and the pass continues. The handlers are:

- `system.policy`: apply the `DevicePolicy`, then start the main Ensure loop;
- `system.permissions`: return the current snapshot without writing;
- `system.repair`: apply the current policy and return the snapshot.

`EnsureHandlers.engine()` returns `UNAVAILABLE` while the main engine is not created. There is no
default policy; no pass writes before the Primary pushes one.

Snapshot meaning (`permissionSnapshot`):

- `accessibility`: `ACCESSIBILITY_COMPONENT` is in `enabled_accessibility_services` and
  `accessibility_enabled == "1"`;
- `vpnAppOp`: `checkOp(android:activate_vpn, main app UID, app.tekit)` is allowed;
- `alwaysOnVpn`: `always_on_vpn_app == app.tekit`;
- `lockdown`: `always_on_vpn_lockdown == "1"`.

Settings writes go through `SettingsStore` list helpers (`:` for accessibility, `,` for icon
blacklist/persistent apps, `;` wrapped for install whitelist), under one lock. `addIconBlacklist`
starts from `rotate,headset` when unset. `setAdbEnabled` writes and reads back for up to 2 s because
the OEM MDM applies the policy asynchronously. The main-scope setters and their targets:

| Ensurer | Effect |
| --- | --- |
| `AccessibilityEnsurer` | Adds tekit's accessibility component and sets `accessibility_enabled=1`. |
| `VpnAppOpEnsurer` | While `vpnEnabled`, allows tekit's `activate_vpn` and sets mdmservice's op to ignored. |
| `AlwaysOnVpnEnsurer` | While `vpnEnabled`, sets `always_on_vpn_app=app.tekit` and `always_on_vpn_lockdown=1`. |
| `VpnIconEnsurer` | Adds `vpn` to `icon_blacklist`. |
| `AssistantEnsurer` | Sets `assistant` to `app.tekit/app.tekit.DockActivity` while `assistantEnabled`; otherwise clears it. |
| `UsbDebuggingEnsurer` | Ensures/removes the USB+ADB helper-policy row and sets `adb_enabled`. |
| `BluetoothEnsurer` | Ensures/removes the Bluetooth helper-policy row. |
| `DocumentsUiEnsurer` | Enables/restores `com.android.documentsui`. |
| `VpnConsentEnsurer` | While `vpnEnabled`, disables `com.android.vpndialogs/.ConfirmDialog`. |
| `AutoActivationEnsurer` | Writes `1`/`0` to `AUTO_ACTIVATION_ENABLED_KEY` for `policy.autoActivation`; an equal value is not rewritten. |
| `PersistentAppsEnsurer` | Adds `alwaysRunApps + com.sprd.engineermode`, removes tekit and entries this engine added that left the policy; the added set is memory-only. |

`VpnAppOpEnsurer`, `AlwaysOnVpnEnsurer` and `VpnConsentEnsurer` return immediately while
`policy.vpnEnabled` is false. The one-shot cleanup is `vpn.restore`; see
[vpn-runtime.md](vpn-runtime.md).

`AutoActivationEnsurer` writes the main-user `Settings.Global` mirror. The main-user Companion reads
that mirror for automatic activation; it does not persist `appState`.

## Display density

All four display methods use the main-user display (`MainScope.display`, user 0), not the daemon
target display. `DisplayHandlers` requires an attached primary session and a positive density for
`display.try`. `DisplayRouter`:

- `baseline(measure)`: returns the recorded `mainScope.baseline`; when absent and `measure=true`,
  measures and records it; otherwise `NOT_FOUND`;
- `tryDensity(density)`: applies and starts a 10 s rollback timer, returns the density to restore;
  a repeated trial keeps the original restore value;
- `confirm()`: cancels the timer and keeps the current density;
- `cancel()`: restores the trial's restore value.

`DisplayDensity` uses the attached session's `windowManager` binder (`companionSession ?:
session`), calls `getInitialDisplayDensity`, `getBaseDisplayDensity`,
`setForcedDisplayDensityForUser` and `clearForcedDisplayDensityForUser` for user 0. `apply` clears
the override when the target equals the panel's initial density. `close()` cancels the timer and
restores an open trial, reporting a failed restore. A window-manager binder absence is `UNAVAILABLE`,
a binder failure `DISCONNECTED`, a refusal `PERMISSION_DENIED`. The timer thread is owned by the
instance and is shut down on close. `BootCoordinator` measures the baseline once at companion attach
when not already recorded; `DisplayRouter` records a measurement requested by the App.

## System actions and daemon lifecycle

`SystemHandlers`:

- `system.startActivity`: requires a flattened `package/activity` (one `/`, non-blank parts, no
  whitespace), runs `/system/bin/am start -W -n <component> --user <targetUserId>` with a 30 s
  wait, and maps a timeout to `TIMEOUT`, nonzero exit to `INTERNAL` with the output tail.
- `system.reboot`: `PowerManager.reboot(null)`; security denial is `PERMISSION_DENIED`, unsupported
  `INTERNAL`. The reply may not arrive because the system reboots.

`CoreHandlers`:

- `system.hello` returns protocol version, daemon version code, pid, uid and lifecycle state.
- `system.status` returns those plus `appUid` (attached session uid or `-1`), `appConnected`,
  `selfRegistered`, `cgroupDetached` and `lastError`.
- `system.stop`: records the current boot count in
  `Settings.Global.tekit_auto_activation_suppressed_boot` through `mainScope.settings` (a settings
  failure is logged and does not block the stop), then schedules shutdown.
- `system.restart`: requires an attached session with a non-blank `sourceDir`; `restartFrom` under
  the exclusive gate; a successful handoff schedules exit after the reply, a failed one returns
  `INTERNAL`.

`system.stop` is the only path that writes the auto-activation suppression key. The two removal
methods do not write it. The Companion's `ActivationAttempts` mark is written by the activation
service when it starts the engineering-mode activation.

`SystemTasks` reads the recent tasks of `targetUserId` (max 32, `RECENT_IGNORE_UNAVAILABLE`) through
`IActivityTaskManager` (Android 10+) or `IActivityManager` (Android 9); it filters to that user, keeps
tasks whose package is installed when the package service is available, converts
`lastActiveTime` from elapsed-realtime to wall clock, and opens task snapshots into a JPEG pipe.
`ForegroundUsage` reads `UsageStats` resume events for `targetUserId` from `since` to now, skips
`ignoredActivities` as `package/class`, merges consecutive resumes of one package into one switch and
keeps at most 2000 newest switches. `usage.foreground` requires the attached session's
`usageStatsManager` binder. The `tasks.*` methods are not exclusive; `tasks.recent` never blocks on
a dead package service.

`LogStreams` owns the stream workers; `CompanionTun` owns the held TUN; `DaemonServer` closes call
descriptors after the handler. These are the descriptor lifetime contracts in [bridge.md](bridge.md).

## Self registration and boot steps

`BootCoordinator.onCompanionAttached` launches the two main-scope boot steps on the daemon scope:

1. `SELF_REGISTRATION`: `SelfRegistration.ensure(session, mdmCatalog, mainScope.settings, system)`:
   read the catalogue and borrow display identity, upsert tekit's main-user row, add `app.tekit` to
   `install_whitelist`, send the MDM refresh broadcast; mark `selfRegistered`.
2. `DISPLAY_BASELINE`: if `mainScope.baseline` is null, measure the main display once and record it.

Each step is idempotent and a failure records `lastError` and logcat without failing the attach. The
primary session attach triggers neither step. The bootstrap helper writes the initial main-user self
row and install whitelist before the daemon starts; the companion attach re-asserts them for its
build metadata. Self-row fields and the borrowed identity are in [mdm.md](mdm.md).

## Service wrappers

- `ProviderClient` opens external ContentProviders through
  `IActivityManager.getContentProviderExternal` with the attribution package `android` (the system
  UID), retries an unavailable provider for 2 s, and maps failures to `RpcException`. It uses
  `Settings` (secure/global), `settings` provider for `SettingsStore`, the OEM providers for
  catalogue/helper policy/login, and the App bridge provider for connection-owner lookup.
- `SettingsStore` reads/writes `Settings.Secure` and `Settings.Global` through the settings
  provider's external handle, passing `_user` for user-scoped operations. It serializes list
  read-modify-write helpers.
- `Packages` wraps the App-supplied `IPackageManager` for the target or main user: uid/info lookup,
  installed list, feature query, uninstall via `deletePackageVersioned` and a local
  `IPackageDeleteObserver2`, enabled-setting writes and reads. Uninstall treats an absent package as
  success, user confirmation as `PERMISSION_DENIED`, internal failure with the package absent as
  done, and waits up to 60 s.
- `Installer` creates, writes and commits a `PackageInstaller` session for the user, checks per-file
  MD5 and size and the reliable-pipe error, waits for the commit result through a local
  `IIntentSender`, then confirms PackageManager reports at least the target version. Session name
  `base.apk` / `splitN.apk`; installer name `com.android.packageinstaller`.
- `AppOps` reads with `checkOpNoThrow`, writes the hidden `setMode` (string op on newer releases,
  int op on older) for `android:activate_vpn`.
- `IflyLogin` reads `content://com.iflytek.iflylogin.userdata/cylogin.json` (bounded to 1 MiB) and
  normalises `userInfo.id`, `classInfo[0].schoolId/id` and `userInfo.grantType`; a missing user,
  school or class yields the empty logged-out state, malformed structure is `PROTOCOL`.
- `ProfileDevices` and `ProfileSetupMain` implement managed-profile reads/create/start/delete and the
  uid-1000 setup helper; the helper's lifecycle and scripts are in
  [bootstrap-helper.md](bootstrap-helper.md).

## Upgrade notes

- A new daemon method is registered through `Handlers`/`FileHandlers`; a write method is added to
  `MutatingMethods`, a descriptor method to `FileHandlers`. The registration order in
  `DaemonRuntime` is not observable through the wire; each handler table rejects a duplicate name.
- The target is validated twice (argument range and managed-profile lookup). A new target rule
  belongs in `DaemonTarget`/`requireManagedTarget`; an operation that acts on user 0 uses
  `MainScope` and must not add a second target.
- Session publication and the first-session wait are part of the dispatch contract. The companion
  bridge starts only after the primary session.
- The lock request bytes, the lock name and the daemon argv (`DaemonMain daemon <userId>`) are shared
  with App, bootstrap and an already running daemon. Changing any of them requires a coordinated
  release.
- Exit hooks are the only cleanup path on shutdown; new long-lived resources register a hook and
  remain closeable from both the hook and the normal handler path.
- Ensure runs the listed kinds in order and applies no policy before the first `system.policy`. The
  main scope writes user 0 only; target-scoped writes use the target `SettingsStore` and package
  wrappers.
- `system.stop` is the single writer of the suppression key; removal operations leave it alone.
- `restartFrom` and `scheduleRestartFrom` rely on the replacement carrying the target user and on the
  shared `CLASSPATH` being the installed APK. A restart from a different target or a stale APK breaks
  the handoff.

## Code paths

| Path | Role |
| --- | --- |
| `daemon/.../DaemonMain.kt` | argv, process setup |
| `daemon/.../DaemonRuntime.kt` | Composition, bridges, sessions, exit, restart, target check |
| `daemon/.../DaemonTarget.kt` | Target range |
| `daemon/.../DaemonLock.kt`, `Handoff.kt` | Instance socket, holder decision, handoff |
| `daemon/.../Lifecycle.kt` | State, exclusive gate, exit hooks |
| `daemon/.../MainScope.kt` | Main-user resources |
| `daemon/.../ensure/*` | Ensure engine, ensurers, snapshot, auto-activation mirror |
| `daemon/.../DisplayHandlers.kt`, `DisplayRouting.kt`, `system/DisplayDensity.kt` | Main display |
| `daemon/.../CoreHandlers.kt`, `SystemHandlers.kt`, `SystemTasks.kt`, `ForegroundUsage.kt` | Lifecycle, system actions, tasks, usage |
| `daemon/.../BootCoordinator.kt`, `mdm/SelfRegistration.kt` | Companion-attach boot steps |
| `daemon/.../system/*` | Provider/package/settings/app-op/login wrappers |
| `daemon/.../DaemonServer.kt`, `AppBridge.kt`, `CompanionTun.kt`, `CompanionOwnerLookup.kt`, `LogStreams.kt` | RPC server and descriptor owners |
| `daemon/.../profile/*` | Profile devices, setup rules, managed-profile deletion |
