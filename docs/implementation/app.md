# app

Implementation contract for the App process: role resolution, `TekitApplication`, `ProductRuntime`,
the daemon handshake and client, startup tracks, activation, and log capture. Platform constraints
are in [`primitives/06-engineer-mode.md`](../primitives/06-engineer-mode.md),
[`primitives/10-bridge.md`](../primitives/10-bridge.md) and
[`primitives/12-acl.md`](../primitives/12-acl.md). Device-only verification boundaries are in
[`architecture/limits.md`](../architecture/limits.md).

Code: [`TekitApplication.kt`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt),
[`RuntimeRole.kt`](../../app/src/main/kotlin/app/tekit/RuntimeRole.kt),
[`ProductRuntime.kt`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt),
[`DaemonClient.kt`](../../app/src/main/kotlin/app/tekit/DaemonClient.kt),
[`DaemonRegistry.kt`](../../app/src/main/kotlin/app/tekit/DaemonRegistry.kt),
[`BridgeProvider.kt`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt),
[`StartupCoordinator.kt`](../../app/src/main/kotlin/app/tekit/StartupCoordinator.kt),
[`StartupTracks.kt`](../../app/src/main/kotlin/app/tekit/StartupTracks.kt),
[`ActivationController.kt`](../../app/src/main/kotlin/app/tekit/ActivationController.kt),
[`EngineerModeActivationService.kt`](../../app/src/main/kotlin/app/tekit/EngineerModeActivationService.kt),
[`logs/`](../../app/src/main/kotlin/app/tekit/logs). The state file and its version are in
[state.md](state.md); VPN runtime is in [vpn-runtime.md](vpn-runtime.md); install/update/removal
paths are in [installation.md](installation.md) and [removal.md](removal.md).

## Process and role

`TekitApplication.onCreate` returns immediately unless the process name equals the package name.
For the `app.tekit` process it:

1. creates the device-protected storage Context and calls `StaleCaches.start`;
2. resolves `RuntimeRole` from the process user and the public `UserManager.getUserProfiles()` count;
3. sets `VpnProcessMode.forwarder = (role == RuntimeRole.COMPANION)`;
4. constructs `ProductRuntime(AppStateStore(deviceProtected.filesDir/app-state.json), appContext,
   logBufferFile, role)`;
5. installs `DaemonCompanionTunChannel` and `DaemonCompanionOwnerBridge` over the runtime's
   `DaemonClient`;
6. calls `runtime.start()` and `StartupCoordinator.start(this, runtime)`.

`RoleResolver.resolve(currentUserId, profileCount)`:

| Input | Role |
| --- | --- |
| `currentUserId == 0` | `COMPANION` |
| non-zero user with `profileCount == 1` | `UNSUPPORTED` |
| non-zero user, any other count (including a failed query = `null`) | `PRIMARY` |

The role is derived at process start and never persisted as product state. Only the managed
`PRIMARY` owns the product-state file; `COMPANION` and `UNSUPPORTED` publish the runtime default
state and neither read nor write `app-state.json`. The process writes no `app-state.json` outside
`app.tekit`; child processes receive an Application instance but return before the runtime exists.

Process differences:

| Area | `PRIMARY` (managed profile) | `COMPANION` (main user) | `UNSUPPORTED` |
| --- | --- | --- | --- |
| Product state | Reads/writes `app-state.json`, log buffer, update recovery | Runtime default `AppState` in memory; no product file, log buffer or update recovery | Runtime default `AppState` in memory; no product file, log buffer or update recovery |
| UI | `SettingsActivity` Compose shell | `SettingsActivity` finishes; no Primary UI | No Primary UI |
| Daemon listener | Yes | Yes | Yes |
| Startup tracks | `CORE_VPN` | `ACTIVATION`, `FORWARDER_VPN` | none |
| VPN process mode | Core | Forwarder | core (not started) |
| Bridge provider | Exports attach/resolveOwner | Exports attach/resolveOwner | Exports attach/resolveOwner |
| Accessibility service | Ignores connection | Hosts activation | Ignores connection |
| Compatibility cleanup | `StaleCaches` | `StaleCaches` | `StaleCaches` |

Every role constructs `AppStateStore` and `DaemonClient`; `TekitApplication` installs the companion
TUN/owner channels for the process and arms `StartupTracks.of(role)`. A non-owning role
(`COMPANION`, `UNSUPPORTED`) runs `ProductRuntime.startCompanion`, which publishes the runtime
default state and neither loads nor saves the store file. The Companion is the role that also arms
activation and the forwarder watch.

## ProductRuntime

`ProductRuntime` is the App's owner of the snapshot, product-state operations, the daemon session,
the VPN intent and log storage. `Snapshot` fields:

`state: AppState`, `daemonConnected`, `daemonStatus: DaemonStatus?`, `permissions:
PermissionSnapshot?`, `statusText`, `lastError`, `lastInstallMessage`, `lastUpdateMessage`,
`lastCompanionRemoveMessage`, `lastManagedProfileDeleteMessage`, `lastAppListMessage`. The snapshot
is published through `snapshotFlow`; a listener API delivers the same values.

Primary start: `store.exists()` is captured, the record loads off the main thread, `vpnWanted` is
set from it, the snapshot and `VpnConfig` publish, `stateLoaded` turns true, `observeVpnStops`
starts, the daemon listener registers, an open update recovers and log storage waits for unlock.
A non-owning start (`COMPANION`, `UNSUPPORTED`) publishes the default snapshot, marks state loaded,
completes `initialStateLoaded` and registers the daemon listener.

Common operations:

- `daemonCall(method, params)`: requires `DaemonRegistry.isConnected()`; a missing daemon, or a
  daemon answering `UNKNOWN_METHOD`/`UNAVAILABLE`, becomes `NEEDS_DAEMON` (`需要 daemon/暂不可用`).
- `updateState` persists the change (Primary) or applies it to the runtime state (a non-owning
  role) and pushes the derived policy soon; a store failure records `lastError`. `persistState` is
  the synchronous form used where the caller must not continue without the record (self update,
  display trial, log filter, app list blocklist).
- `updateConfig` persists a config change for the Primary, applies it to the runtime state for a
  non-owning role, pushes the device policy only for the Primary, and applies the log config.
- `refresh`/`retryHandshake` re-run the daemon handshake.
- `stopDaemon` calls `system.stop` and publishes the disconnected state.
- `startVpn`/`disableVpn` implement the Primary switch; a non-Primary role returns without action.
  The disable path and restore contract are in [vpn-runtime.md](vpn-runtime.md).
- Display operations call `display.baseline/try/confirm/cancel`; the App persists the trial record
  through `beginDisplayTrial`/`confirmDisplayTrial`/`clearDisplayTrial` and clears it after a
  successful cancel.
- `installPackage`, `uninstall`, `updateSelf`, `removeCompanion`, `deleteManagedProfile` delegate to
  the package, update and removal owners and publish their messages.
- `appListPlan`/`appListApply`, `updateAppListBlocklist` and `repairPermissions` cover the catalogue
  sync and permission repair.
- `iflyLogin` and `startOemActivity` call the daemon methods.
- Logs: `captureLogNow`, `clearLogs`, `logView`, `logLines`, `logDocument`, `setLogFilter`.

`ProductRuntimeMode` decides product-state ownership and listener registration:
`ownsProductState = (role == PRIMARY)`; `registersDaemonListener` is true for all three roles.

## Daemon handshake

`onDaemonChanged` cancels a running handshake, publishes disconnected/connected state, and starts a
handshake. The handshake:

1. calls `system.hello` and `system.status`; a protocol version other than `PROTOCOL_VERSION` is
   `PROTOCOL`; `PERMISSION_DENIED`/`UNAVAILABLE` is retried up to three times, 200 ms apart;
2. compares `HelloResult.daemonVersionCode` with `DaemonVersionCheck.appCode`:
   - lower or higher → version mismatch; the status is published with the mismatch message and no
     restart starts;
   - equal → the session steps;
3. for `PRIMARY`, under `vpnPolicyLock`, pushes `system.policy` with
   `state.config.toDevicePolicy(vpnEnabled = vpnWanted)` and reads `system.permissions`. A daemon
   without either method (`UNKNOWN_METHOD`) remains connected and records no failure against the
   step; other failures set `lastError`.
4. for `COMPANION` (and `UNSUPPORTED`), publishes only the connected state and does not push policy
   or read permissions. `HandshakeSteps.pushesPolicyAndPermissions` is true only for `PRIMARY`.

A matching handshake publishes `daemonConnected = true`, the status, the permission snapshot and
`daemon 已连接（<state>，pid <pid>）`. The handshake runs from the runtime scope; a dead binder clears
the connection through `DaemonRegistry`.

The App's daemon client and registry contracts, including retries, timeouts, descriptor closing and
the typed snapshot/TUN/owner calls, are in [bridge.md](bridge.md).

## Startup tracks

`StartupTracks.of(role)` arms:

- `PRIMARY`: `CORE_VPN`;
- `COMPANION`: `ACTIVATION`, `FORWARDER_VPN`;
- `UNSUPPORTED`: none.

`StartupCoordinator.start` is once per process. It arms `ActivationController.start()` for
`ACTIVATION`, then waits for the first unlock (`UnlockState.runWhenUnlocked`) and starts the role's
watch. Repeated boot/activity/accessibility entry points are no-ops.

`CORE_VPN` watch (`watchCoreVpn`): every 5 s (200 ms while `configLoaded` is false) it checks the
Primary VPN intent and prerequisites, then calls `VpnController.start`:

1. `configLoaded` and `vpnWanted` must be true;
2. a `Running`/`Starting` service resets the failure backoff;
3. a start attempt inside its backoff window is skipped;
4. `VpnController.consentIntent` must be null;
5. the mihomo profile must read and validate through `MihomoCore.validate`;
6. it arms the next backoff and starts the service.

The backoff starts at 5 s and doubles to 60 s; it resets when a service reaches
`Running`/`Starting`. The watch reads `AppState.vpnWanted`; a system revocation does not clear that
intent.

`FORWARDER_VPN` watch (`watchForwarder`): every 5 s it reads the main user's
`Settings.Secure.always_on_vpn_app` and applies `VpnStartupPolicy.followForwarder`:
`START` when the App is selected, consent is not pending and the service is not live; `STOP` when
another package or none is selected and the service is live; otherwise `NONE`. The forwarder has no
local profile or VPN intent decision. `VpnStartupPolicy.isLive` is `Running` or `Starting`.

`BootReceiver` handles `ACTION_BOOT_COMPLETED` by calling `StartupCoordinator.start`; the App process
start already does this and the call is idempotent. The accessibility service triggers automatic
activation on connect and on `ACTION_USER_PRESENT` through `ActivationController`.

## Activation

`ActivationController` is the Companion-side entry for starting the daemon through the
engineering-mode page.

- `activate(activity)` (user action): requires `COMPANION`, an unlocked screen and no connected
  daemon; if the accessibility service is absent it shows the message and opens accessibility
  settings; otherwise it starts the activation thread. It waits up to 2 s for an existing daemon to
  attach (60 s while an attach call is in flight), then reads the accessibility service and starts
  the automation.
- `autoActivate()`: requires `EngineerModeActivationService.current()`, role `COMPANION`, no
  connected daemon, unlocked screen, no `ActivationAttempts` mark for the current period, a
  managed-profile marker target from `CompanionTarget`, and no boot suppression. It reads the
  `AUTO_ACTIVATION_ENABLED_KEY` mirror (missing/unknown means enabled), confirms no daemon is
  present for 3 s (no registry connection/attaching and `DaemonPresence.probe() == ABSENT`), then
  starts the activation service on the main thread. The conditions are rechecked before starting.
- `onUserPresent()` posts `autoActivate` at 0, 500 and 2000 ms.
- `start()` registers a daemon death listener that calls `autoActivate` when the daemon goes away.
- Activation attempts are stored in device-protected SharedPreferences (`activation` /
  `attemptedPeriod`) keyed by `"<boot count>:<package lastUpdateTime>"`; the mark is written
  synchronously by `EngineerModeActivationService.startActivation`. The mark is a separate file
  from `app-state.json`.
- Boot suppression compares `Settings.Global.BOOT_COUNT` with
  `tekit_auto_activation_suppressed_boot`; a missing, malformed or different value does not suppress.
  The target marker is parsed as a user id in `1..99999`; a missing or invalid marker means no target.

`EngineerModeActivationService` (accessibility service) is the Companion's execution side:

- on connect, only the `COMPANION` role becomes the current service; the service remains otherwise
  inert;
- `startActivation` requires role `COMPANION`, no running/finishing automation, no connected daemon,
  unlocked screen and a management target; it marks the attempt, reads the installed App's
  `sourceDir`, builds `DaemonCommand.command(sourceDir, target)`, starts a full-screen white
  accessibility overlay, launches the vendor engineering-mode activity and drives
  `EngineerModeAutomator` every 400 ms;
- the automation success signal is the daemon connecting through `DaemonRegistry`, not the page
  text; a 60 s timeout ends the attempt. Ten taps on the overlay or `onInterrupt` are manual exits;
- the overlay is removed after the vendor page leaves the foreground (up to 5 s, then one more Home
  press), except the manual escape, which removes it at once;
- `finishActivation` reports a message to `ActivationController`, removes the daemon listener, and
  leaves the page when it is in front.

`DaemonPresence.probe` connects to the instance lock socket without writing: connection refused is
`ABSENT`, permission denied is `PRESENT` (the holder exists but the App cannot connect), and any
other failure is `UNKNOWN`.

## Logs

Log product state is separate from `AppState`:

- shared storage file `/sdcard/tekit/logbuffer` (`DaemonCommand.LOG_BUFFER_PATH`); the buffer size is
  `config.logCollect.bufferMegabytes` MiB (64 default);
- the buffer opens after the first unlock (`ACTION_USER_UNLOCKED` or
  `UserManager.isUserUnlocked`), waiting up to 30 s for shared storage to mount;
- `ProductRuntime` owns `LogBuffer`, `LogSession`, `LogCollector`, `LogLines` and `LogViewBuilder`.
  `logs: StateFlow<LogsState>` carries `revision`, `collecting` and `lastError`, refreshed at most
  every 250 ms while capture is active.

`LogCollector` holds one daemon logcat pipe while enabled. It starts with a backlog read that ends at
the marker line or the first line newer than the open time; it runs a worker that persists stored
lines, reads dmesg snapshots while an event is open, and fetches whole-logcat and dmesg snapshots for
open events. The collector restarts a stream with a backoff of 1 s doubling to 32 s while the daemon
stays attached; a daemon attach restarts capture, and a daemon detach cancels it. Capture stops on
`LogCollectConfig.enabled = false`.

`LogSession` stores lines and events through `LogBuffer`; `LogViewBuilder` builds a filtered
`LogView` with the full timeline anchors. `LogContentProvider` (`app.tekit.logs`, not exported,
`text/plain`) serves one event's saved-filter lines through a proxy file descriptor; the UI opens it
with `ACTION_VIEW` and a read grant. The log page's filter is persisted in `AppState.logFilter`; log
collection configuration and triggers are in `AppConfig.logCollect`.

## Upgrade notes

- A protocol/bridge change requires the App and daemon in the same APK release; the handshake
  rejects a version mismatch and never starts a restart from it.
- The role is derived from the user and the profile list; do not persist it. The `VpnProcessMode`
  flag is set before any service is started. The Companion keeps no product file; a new Companion
  feature that needs persisted state must use a device-backed setting with an explicit owner.
- The handshake's policy push and permission read happen only for `PRIMARY`. A new session step
  must preserve the attach-race retry and the `UNKNOWN_METHOD` tolerance used by the handshake.
- `DaemonRegistry` reports attach/death once and keeps a superseded attachment for handoff; consumers
  must observe the registry rather than bind the daemon.
- `StartupCoordinator` is once per process; the `BootReceiver` call is idempotent. The core watch
  retries while `vpnWanted` is true, the forwarder watch follows the main-user always-on selection.
- The log buffer path, size and collectors share storage with the bootstrap; changes to the path or
  the file format require a migration and a matching bootstrap/release update.
- `ActivationAttempts` is keyed by boot count and package update time; the mark is written
  synchronously before the automation starts. `system.stop` writes boot suppression; removal methods
  do not.

## Code paths

| Path | Role |
| --- | --- |
| `app/.../TekitApplication.kt`, `RuntimeRole.kt` | Process entry, role resolution, runtime wiring |
| `app/.../ProductRuntime.kt` | Snapshot, state, handshake, feature entry points |
| `app/.../DaemonClient.kt`, `DaemonRegistry.kt`, `DaemonPresence.kt` | Daemon transport and presence |
| `app/.../HandshakeSteps.kt`, `DaemonVersionCheck.kt` | Handshake decisions |
| `app/.../StartupCoordinator.kt`, `StartupTracks.kt`, `BootReceiver.kt` | Startup tracks |
| `app/.../ActivationController.kt`, `EngineerModeActivationService.kt` | Manual/automatic activation |
| `app/.../ActivationAttempts.kt`, `CompanionSuppression.kt`, `CompanionTarget.kt` | Activation state |
| `app/.../DaemonCommand.kt`, `protocol/.../DaemonLaunch.kt` | Direct daemon command |
| `app/.../logs/*` | Buffer, session, collector, view, content provider |
| `app/.../state/*` | Product state (see [state.md](state.md)) |
