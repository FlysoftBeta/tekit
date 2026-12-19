# daemon

Implementation contract for the `tekit-daemon` process: entry arguments, target validation, instance
lock and handoff, lifecycle gate, main-user scope, Ensure, display, system actions, boot steps and
handler registration. Platform constraints are in
[`primitives/05-state.md`](../primitives/05-state.md),
[`primitives/07-hidden-api.md`](../primitives/07-hidden-api.md),
[`primitives/09-system-context.md`](../primitives/09-system-context.md),
[`primitives/10-bridge.md`](../primitives/10-bridge.md) and
[`primitives/12-acl.md`](../primitives/12-acl.md). Device-only verification boundaries are in
[architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`DaemonMain.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt),
[`DaemonRuntime.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
[`DaemonTarget.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonTarget.kt),
[`DaemonLock.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt),
[`Handoff.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/Handoff.kt),
[`Lifecycle.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt),
[`MainScope.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt),
[`ensure/`](../../daemon/src/main/kotlin/app/tekit/daemon/ensure),
[`companion/`](../../daemon/src/main/kotlin/app/tekit/daemon/companion),
[`install/FrameworkInstall.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/install/FrameworkInstall.kt),
[`update/UpdateFlow.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt),
[`DisplayHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DisplayHandlers.kt),
[`SystemHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/SystemHandlers.kt),
[`CoreHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/CoreHandlers.kt),
[`mdm/BootCoordinator.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/BootCoordinator.kt). Wire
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

## Shell and runtime boundaries

- The shell bootstrap (`tekit-adb`, uid 2000) and the profile helper
  (`app.tekit.daemon.ProfileSetupMain`, uid 1000) are one-shot helpers run from the pushed APK. The
  profile helper creates or adopts the managed profile and writes its marker; the bootstrap ensures
  the install whitelist and installs the single pushed base APK into the managed profile with a
  shell-owned `PackageInstaller` session. The host installs no main Companion and no main-user
  configuration ([bootstrap-helper.md](bootstrap-helper.md)).
- The daemon is a uid-1000 process for one managed target with the fixed main scope of user 0. It
  owns the main-user settings, policy outputs and package-install actions; it persists no product
  file and reads none. Its only persisted operation record is the bounded setup journal in the
  main-user `Settings.Global` scope (see [Companion setup](#companion-setup)). The daemon has no
  boot service; its bridge attach loop opens the exported App bridge provider and can thus start a
  stopped placement process, including the Primary. There is no explicit cross-user boot order.
- The Managed Primary owns `app-state.json`, the setup intent and the VPN product state. The
  Companion has no product file and no VPN switch; its generic methods are limited to `system.hello`,
  `system.status` and `dock.open` ([protocol.md](protocol.md)); the main-user forwarder additionally
  uses the typed companion-TUN offer/withdraw calls.
- The daemon install primitive (`FrameworkInstall`) accepts base plus splits, ensures the
  installation's install whitelist and sends no MDM row or catalogue refresh; the shell bootstrap
  installs one base APK without the primitive. There is no host split feature.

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
| `CompanionSetupHandlers` | `companion.setup` |
| `CompanionRemoveHandlers` | `companion.remove` |
| `DockHandlers` | `dock.open` |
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
| `ensureEngine` | `EnsureEngine.forMainScope(policyScope(), installed = { mainCompanionInstalled })` created once in `attach` | stopped/restarted by handlers, setup and exit hooks; gated by the main package |
| `appUid` | attached companion UID, else the main package lookup for `app.tekit` | computed on access |
| `mainCompanionInstalled` | main package service lookup for `app.tekit`; missing or unreadable package state is false | computed on access |
| `baseline` | measured once by the companion attach or `display.baseline(measure=true)` | instance lifetime |

The Ensure `PolicyScope` uses the main `settings`, main packages, main `appUid`, the shared
device-wide `AppOps` and `HelperPolicyStore`. The main engine runs the main ensure kinds including
`AssistantEnsurer`, and `AutoActivationEnsurer` runs in its pass and writes the main-user mirror.
The loop and every pass write only while the main Companion is installed. Main-scope handlers use
`mainScope.settings`; no handler writes the target user's settings through the target-user
`SettingsStore` at the runtime root.

## Ensure

`EnsureEngine` reconciles one policy scope with one pass over the ensurers. A pass holds `passLock`;
`apply`, `repair` and `snapshot` take the same lock, so a policy change, a repair, the loop and a
snapshot never observe a half-applied pass. The policy is stored in memory and is null until the
first `system.policy`; a pass with no policy applies nothing. `start(scope)` runs a pass at once and
then every 10 s. `stop()` cancels and waits for an in-flight pass; it is idempotent and does not
clear the policy. `restart(scope)` revives a stopped loop when the main Companion is installed.

The main engine's gate is the main-user `app.tekit` package (`MainScope.mainCompanionInstalled`):
the loop, a pass, a policy apply and a repair write only while the package is installed. While it is
absent, `system.policy` records the policy without applying it, `system.repair` returns the snapshot
without applying, and the loop does not start; a missing or unreadable package state leaves the gate
closed. The gate is derived from the main package service on every call; no persistent flag is kept.
The policy remains recorded for the later install.

Pass order (`mainEnsureKinds()` = `ensureKinds(includeAssistant = true)`):

1. `ACCESSIBILITY`
2. `VPN_APP_OP`
3. `ALWAYS_ON_VPN`
4. `VPN_ICON`
5. `ASSISTANT`
6. `USB_DEBUGGING`
7. `BLUETOOTH`
8. `DOCUMENTS_UI`
9. `VPN_CONSENT`
10. `PERSISTENT_APPS`
11. `AUTO_ACTIVATION`

Each ensurer is wrapped by `GuardedEnsurer`: a `NOT_FOUND` or `IllegalArgumentException` is logged
as unavailable, other failures are logged and the pass continues. The handlers are:

- `system.policy`: apply the `DevicePolicy` and start the main Ensure loop when the main Companion
  is installed; otherwise record the policy only;
- `system.permissions`: return the current snapshot without writing;
- `system.repair`: apply the current policy and return the snapshot when the main Companion is
  installed; otherwise return the snapshot.

`EnsureHandlers.engine()` returns `UNAVAILABLE` while the main engine is not created. There is no
default policy; no pass writes before the Primary pushes one and the main Companion is installed.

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
| `AssistantEnsurer` | Sets `assistant` to `app.tekit/app.tekit.DockActivity`, the Companion's Assistant trampoline to the managed dock. |
| `UsbDebuggingEnsurer` | Ensures/removes the USB+ADB helper-policy row and sets `adb_enabled`. |
| `BluetoothEnsurer` | Ensures/removes the Bluetooth helper-policy row. |
| `DocumentsUiEnsurer` | Enables/restores `com.android.documentsui`. |
| `VpnConsentEnsurer` | While `vpnEnabled`, disables `com.android.vpndialogs/.ConfirmDialog`. |
| `AutoActivationEnsurer` | Writes `1`/`0` to `AUTO_ACTIVATION_ENABLED_KEY` for `policy.autoActivation`; an equal value is not rewritten. |
| `PersistentAppsEnsurer` | Adds `alwaysRunApps + com.sprd.engineermode`, removes tekit and entries this engine added that left the policy; the added set is memory-only. |

`VpnAppOpEnsurer`, `AlwaysOnVpnEnsurer` and `VpnConsentEnsurer` return immediately while
`policy.vpnEnabled` is false. The one-shot cleanup is `vpn.restore`; see
[vpn-runtime.md](vpn-runtime.md).

`AutoActivationEnsurer` is the only writer of the main-user `Settings.Global` mirror and writes
`1`/`0` from `policy.autoActivation`. The `AppConfig.autoActivation` default of true is the Primary's
product intent, and the mirror is only its delivery to the main user. The Companion reads that
mirror for automatic activation and treats only `1` as enabled; a missing or unrecognised value is
disabled. The Companion does not persist `AppState`.

## Companion setup

`companion.setup` is a primary-only, exclusive generic method with no parameters. Its result is
`CompanionSetupResult(failures)`; an empty failure list means the main Companion is installed and
configured. The handler requires a valid managed target (`BAD_REQUEST`), an attached primary
session (`UNAVAILABLE`), and the captured main-user package service, installer and ensure engine
(`UNAVAILABLE` when absent). One run captures the services at its start so a primary session that
ends during the install cannot change the install or row path. The explicit App retry reaches this
operation only through a handshake whose `system.policy` push and `system.permissions` read
succeeded; the daemon still requires the recorded policy before any setup write.

The operation order:

1. Stop the main ensure engine so a pass cannot write during the protection window.
2. Require the recorded Primary policy (`engine.currentPolicy()`); a missing policy records a
   `UNAVAILABLE` failure prefixed `check the main policy is recorded:` and skips every further setup
   step; the cleanup still restarts the main ensure, which has no policy and performs no pass write.
   The ensure engine is still stopped first.
3. Recover a previous operation journal if the main-user `Settings.Global` key
   `tekit_companion_setup_journal` is present. A malformed journal is an `INTERNAL` failure.
   Restore the journal's Private DNS, its main VPN settings (the captured values are always
   restored), and mdmservice for its captured UID. Every recovery
   restore step is attempted even when an earlier one fails. Clear the journal only when all three
   restores succeeded; a restore or clear failure keeps the journal, records the failures and stops
   the run before any new capture, protection, Private DNS or install write; the cleanup still
   restarts the main ensure, which may apply the recorded policy.
4. Capture the main Private DNS (`private_dns_mode`, `private_dns_specifier`) and the main VPN
   protection state (always-on app, always-on lockdown, VPN confirm-dialog enabled state,
   mdmservice main-user UID and its `activate_vpn` AppOp mode; the UID and mode are null when
   mdmservice is not installed). Write the journal before any protection or DNS write. The journal
   format has the header `tekit.companion.setup.journal/1`, one `key=value` line per captured field,
   percent-encoded strings with `~` for null and canonical decimal integers; decoding rejects an
   unknown header, unknown/duplicate/missing keys, malformed escapes, non-canonical values and
   trailing content. A surviving journal is never overwritten (`UNAVAILABLE`); the journal value is
   read back within a 2 s bounded window and a value that does not become visible fails the run.
   A failed journal write stops before protection, Private DNS and install writes; the cleanup still
   restarts the main ensure, which may apply the recorded policy.
5. Apply the one-shot pre-install protection: clear the main always-on VPN app and lockdown, disable
   `com.android.vpndialogs/.ConfirmDialog` (a missing package is ignored), and set mdmservice's
   `activate_vpn` AppOp to ignored while it is installed.
6. Force the main Private DNS to loopback: `private_dns_specifier = 127.0.0.1` and
   `private_dns_mode = hostname`. Kill mdmservice by its exact main-user UID with
   `ProviderClient.killUid`, wait for the UID's processes to stop, then open the OEM provider to
   restart it under the forced DNS; the stop and restart polls are bounded by 20 s.
7. Write tekit's main-user self row from the attached primary session's installation build
   (`SelfRegistration.assert`). The row is written before the main install.
8. If the main Companion is installed, ensure its install whitelist through `FrameworkInstall` and
   send the catalogue refresh, then require it still installed. Otherwise install the main Companion
   from the managed installed APK (`primary.sourceDir`) through `FrameworkInstall` with one
   descriptor, the primary build's size/md5/version and a 120 s install timeout, then send the
   explicit catalogue refresh. The shared device-wide code is never installed twice.
9. Apply the recorded main policy while the forced-offline window is active: restore the captured
   main package services when the session changed, restart the main ensure loop, run a synchronous
   repair and read the state back through a bounded 5 s / 200 ms poll. The proof requires the main
   `app.tekit` version to equal the primary `versionCode`, accessibility enabled, `assistant`
   equal to `app.tekit/app.tekit.DockActivity`, and the main-user auto-activation mirror equal to
   `policy.autoActivation` (`1`/`0`), regardless of `policy.vpnEnabled`. While `policy.vpnEnabled`
   is true it also requires the App's `activate_vpn` AppOp allowed, always-on app `app.tekit`,
   lockdown `1`, the confirm dialog disabled (a missing dialog package counts as disabled) and
   mdmservice's AppOp ignored (a missing mdmservice is not applicable). These are the only proof
   outputs: USB debugging, Bluetooth, DocumentsUI, alwaysRunApps and persistent apps are
   steady-state ensure outputs and are not checked by setup proof. Any unmet gate fails this stage
   with `INTERNAL: the post-install state is not verified: ...`. The stage returns whether a
   VPN-enabled policy's proof passed, which is the only condition that lets cleanup keep the VPN
   protection.
10. Verify the main self row: it must exist, its `versionCode` and `md5` must equal the primary
    build's, and the main Companion must be installed.

Cleanup runs after the ordered stages even when a stage failed, in order:

- restore the captured Private DNS when the DNS write was attempted;
- restore the captured always-on VPN, confirm-dialog state and mdmservice AppOp when the protection
  was attempted, unless the post-install VPN protection was verified in this run; a VPN-disabled
  policy or a failed proof restores the captured values;
- restart mdmservice for the captured UID when the mdmservice kill/restart was attempted, so it
  restarts again under the restored Private DNS;
- clear the journal only when it was written and all three restores succeeded; a clear failure is
  recorded and keeps the journal;
- restart the main ensure loop and run a repair when the main Companion is installed, after
  re-attaching the captured primary session if the live main package services were withdrawn.

A failure records one `CompanionSetupFailure` with the failed operation as the message prefix
(`<what>: <detail>` for an `RpcException`, keeping its code; other failures become `INTERNAL` with
`could not <what>: ...`). The first failed stage stops the remaining stages; cleanup still runs.
Completed side effects (row, install) are kept and no rollback is attempted. The exclusive gate holds
the policy, update and removal operations off for the whole run.

The journal is transient operation recovery in the main-user settings of the daemon's fixed scope,
not product state and not a daemon product file. Recovery is a next-setup recovery, not a
daemon-start recovery. The App's `CompanionSetupIntent` remains the App's own record; the daemon
does not read or write it.

## Dock

`dock.open` is a non-exclusive generic method, companion-only through the method ACL, with no
parameters and no result. Its handler also requires an attached companion session
(`PERMISSION_DENIED`) and that the daemon's target is still a managed profile of user 0
(`BAD_REQUEST`). It starts the fixed component `app.tekit/app.tekit.DockActivity` in the managed
target with the same `am start -W -n <component> --user <targetUserId>` shape as
`system.startActivity`: a 30 s wait maps a timeout to `TIMEOUT`, a nonzero exit to `INTERNAL` with
the output tail, and a spawn refusal to `PERMISSION_DENIED` or `INTERNAL`. The call carries no
component, no target and no product data, writes no product, catalogue or setting state, and falls
back to no main-user activity. The primary session is refused this companion-only method; the
primary's generic `system.startActivity` remains a separate exclusive system action with a
caller-chosen component.

## Installation update

`update.install` updates only the `app.tekit` placements that exist. It always installs or updates
the managed App and updates the main Companion only when it is installed at call start. With the
main Companion present it writes the target main-user row, installs the main Companion from the
request stream through `FrameworkInstall` (whitelist plus one PackageInstaller session), rewrites
the row to the installed build, sends the explicit catalogue refresh, installs the managed App from
the main Companion's installed source directory through the same primitive, and schedules a restart
from the managed installed path. With the main Companion absent it installs the managed App from
the request stream through the primitive, sends the explicit refresh, and schedules the same restart;
it writes no main row and creates no main Companion. The target version is at least the maximum of
the installed managed and, when present, main versions, and the request signer matches each installed
placement. The update has no rollback to the previous build and does not change the App's setup
intent. The full order and failure handling are in [installation.md](installation.md).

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
  `cgroupDetached` and `lastError`.
- `system.stop`: records the current boot count in
  `Settings.Global.tekit_auto_activation_suppressed_boot` through `mainScope.settings` (a settings
  failure is logged and does not block the stop), then schedules shutdown.
- `system.restart`: requires an attached session with a non-blank `sourceDir`; `restartFrom` under
  the exclusive gate; a successful handoff schedules exit after the reply, a failed one returns
  `INTERNAL`.

`system.stop` is the only path that writes the auto-activation suppression key. The two removal
methods do not write it. The Companion's `ActivationAttempts` mark is written only by the activation
service when it starts an automatic engineering-mode activation; the manual Status command and the
removal methods do not write it.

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

## Boot steps and self row

`BootCoordinator.onCompanionAttached` launches one main-scope boot step on the daemon scope:
`DISPLAY_BASELINE` measures the main display once when `mainScope.baseline` is null and records it.
The step is idempotent and a failure records `lastError` and logcat without failing the attach. The
primary session attach triggers no boot step. A companion attach writes no MDM row and sends no
catalogue refresh.

The self row is written only by the operations that own its state: `companion.setup` before the
main Companion install, `update.install` when the main Companion is installed at call start,
`mdm.appListApply` only while the main Companion is installed, and `companion.remove` recovery while
a main App session is attached. `SelfRegistration` is row-only: it does not ensure the whitelist or
send the refresh; the install primitive owns the whitelist and the MDM compositions send the
refresh explicitly. The bootstrap helper ensures `app.tekit` in the install whitelist and writes no
self row. Self-row fields, the borrowed display identity and the refresh call sites are in
[mdm.md](mdm.md).

## Service wrappers

- `ProviderClient` opens external ContentProviders through
  `IActivityManager.getContentProviderExternal` with the attribution package `android` (the system
  UID), retries an unavailable provider for 2 s, and maps failures to `RpcException`. It uses
  `Settings` (secure/global), `settings` provider for `SettingsStore`, the OEM providers for
  catalogue/helper policy/login, and the App bridge provider for connection-owner lookup. It kills
  one specific UID and reports whether a UID has a running process (`killUid`, `isUidRunning`) for
  the setup forced-offline window.
- `SettingsStore` reads/writes `Settings.Secure` and `Settings.Global` through the settings
  provider's external handle, passing `_user` for user-scoped operations. It serializes list
  read-modify-write helpers and owns the install-whitelist add/remove helpers. The setup operation
  journal is stored through the same global settings handle under `tekit_companion_setup_journal`.
- `FrameworkInstall` is the install primitive: validate the request, ensure the package's
  `install_whitelist` entry, then run one `Installer` session for base plus splits; it reads and
  writes no MDM row and sends no catalogue refresh. `mdm.install`, `update.install` and
  `companion.setup` compose it with their explicit refresh.
- `Packages` wraps the App-supplied `IPackageManager` for the target or main user: uid/info lookup,
  installed list, feature query, uninstall via `deletePackageVersioned` and a local
  `IPackageDeleteObserver2`, enabled-setting writes and reads. Uninstall treats an absent package as
  success, user confirmation as `PERMISSION_DENIED`, internal failure with the package absent as
  done, and waits up to 60 s.
- `Installer` creates, writes and commits a `PackageInstaller` session for the user, checks per-file
  MD5 and size and the reliable-pipe error, waits for the commit result through a local
  `IIntentSender`, then confirms PackageManager reports at least the target version. Session name
  `base.apk` / `splitN.apk`; installer name `com.android.packageinstaller`.
- `AppOps` reads the current mode with `checkOpNoThrow` (used by the setup capture, proof and
  restore) and writes the hidden `setMode` (string op on newer releases, int op on older) for
  `android:activate_vpn`.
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
- Ensure runs the listed kinds in order and applies no policy before the first `system.policy` or
  while the main Companion is not installed. The gate is the main package state, not the App's setup
  intent. The main scope writes user 0 only; target-scoped writes use the target `SettingsStore` and
  package wrappers.
- Companion setup requires the recorded Primary policy and holds the exclusive gate for its whole
  run. Its operation journal is `Settings.Global.tekit_companion_setup_journal` in the main-user
  scope; the header/field format is a compatibility contract with the next setup's recovery. The
  journal is cleared only after the restore steps succeed and is never overwritten while present.
- `system.stop` is the single writer of the suppression key; the removal and setup operations leave
  it alone.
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
| `daemon/.../companion/CompanionSetup*.kt`, `DockHandlers.kt` | `companion.setup` flow/journal/proof and `dock.open` |
| `daemon/.../install/FrameworkInstall.kt`, `InstallHandlers.kt`, `UninstallHandlers.kt` | Install primitive and install/uninstall compositions |
| `daemon/.../update/UpdateHandlers.kt`, `UpdateFlow.kt` | Existing-placement installation update and restart |
| `daemon/.../DisplayHandlers.kt`, `DisplayRouting.kt`, `system/DisplayDensity.kt` | Main display |
| `daemon/.../CoreHandlers.kt`, `SystemHandlers.kt`, `SystemTasks.kt`, `ForegroundUsage.kt` | Lifecycle, system actions, tasks, usage |
| `daemon/.../mdm/BootCoordinator.kt`, `mdm/SelfRegistration.kt` | Companion-attach display baseline and the row-only self row |
| `daemon/.../companion/CompanionRemoveHandlers.kt`, `profile/ManagedProfileDelete*.kt` | Main-side removal and managed-profile deletion |
| `daemon/.../system/*` | Provider/package/settings/app-op/login wrappers |
| `daemon/.../DaemonServer.kt`, `AppBridge.kt`, `CompanionTun.kt`, `CompanionOwnerLookup.kt`, `LogStreams.kt` | RPC server and descriptor owners |
| `daemon/.../profile/*` | Profile devices, setup rules, managed-profile deletion |
