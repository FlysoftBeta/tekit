# app

Implementation contract for the App process: role resolution, `TekitApplication`, `ProductRuntime`,
the daemon handshake and client, startup tracks, activation, and log capture. Platform constraints
are in [`primitives/06-engineer-mode.md`](../primitives/06-engineer-mode.md),
[`primitives/10-bridge.md`](../primitives/10-bridge.md) and
[`primitives/12-acl.md`](../primitives/12-acl.md). Device-only verification boundaries are in
[architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`TekitApplication.kt`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt),
[`RuntimeRole.kt`](../../app/src/main/kotlin/app/tekit/RuntimeRole.kt),
[`ProductRuntime.kt`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt),
[`MainActivity.kt`](../../app/src/main/kotlin/app/tekit/MainActivity.kt),
[`DockActivity.kt`](../../app/src/main/kotlin/app/tekit/DockActivity.kt),
[`DaemonClient.kt`](../../app/src/main/kotlin/app/tekit/DaemonClient.kt),
[`DaemonRegistry.kt`](../../app/src/main/kotlin/app/tekit/DaemonRegistry.kt),
[`BridgeProvider.kt`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt),
[`StartupCoordinator.kt`](../../app/src/main/kotlin/app/tekit/StartupCoordinator.kt),
[`StartupTracks.kt`](../../app/src/main/kotlin/app/tekit/StartupTracks.kt),
[`VpnStartupPolicy.kt`](../../app/src/main/kotlin/app/tekit/VpnStartupPolicy.kt),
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
6. calls `runtime.start()` and `StartupCoordinator.start(this, runtime)`;
7. for `PRIMARY`, calls `DockController.start(this, runtime)` so the dock grid, icons and history
   are loaded before the first dock opening.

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
| Product state | Reads/writes `app-state.json` (schema 3 with `companionSetupIntent`) and log buffer; runs update recovery | Runtime default `AppState` in memory; no product file, log buffer or update recovery | Runtime default `AppState` in memory; no product file, log buffer or update recovery |
| UI | `SettingsActivity` Compose shell | `MainActivity` attempts automatic activation and opens the `DockActivity` Assistant trampoline; `SettingsActivity` finishes; no Primary UI | No Primary UI |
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

Primary start: `store.exists()` is captured before the first load; the record is loaded through
`CompanionSetupTrigger.loadOrSeedFreshInstall`, so a missing record is seeded
`CompanionSetupIntent.PENDING` and persisted before the initial snapshot and before the installer
appConfig can write the record. `vpnWanted` is set from the record, the snapshot and `VpnConfig`
publish, `stateLoaded` turns true, `observeVpnStops` starts, the daemon listener registers, an open
update recovers and log storage waits for unlock. A non-owning start (`COMPANION`, `UNSUPPORTED`)
publishes the default snapshot, marks state loaded, completes `initialStateLoaded` and registers
the daemon listener. The non-owning role has no product file and never calls the store.

The Primary setup intent (`AppState.companionSetupIntent`, schema 3):

- A fresh record is seeded `PENDING`; a record from an earlier schema or without the field decodes
  as `DONE`. The installed installer appConfig applies only to a fresh record and preserves the
  seeded intent.
- After a handshake whose `system.policy` push and `system.permissions` read both succeeded, the
  Primary requests `companion.setup` once per process while the intent is `PENDING`. An empty
  failure list records `DONE` only while the intent is still `PENDING`; a failed or uncertain reply,
  an RPC exception or process death leaves `PENDING`, publishes the failure in `lastError` and is
  not retried automatically in that process. A later process's handshake can request it again.
- `removeCompanion` writes `REMOVED` and persists it before the daemon call; when that write fails
  the call is not started. The intent stays `REMOVED` for every call outcome (success, returned
  failures, failed or uncertain reply).
- `updateSelf` does not change the intent.
- `retryCompanionSetup` is the explicit Maintenance action for every recorded intent: it requires
  `PRIMARY` and a connected daemon, records `PENDING` and clears this process's one-shot. It is
  suspend: it joins an active `handshakeJob` and, when that wait did not request setup, runs one
  `handshake(daemon)`. The setup request still comes only from the handshake's
  `runHandshakeSteps` after `system.policy` and `system.permissions` succeed, so the retry never
  calls `requestCompanionSetup` directly. It returns true only when the handshake requested setup;
  an active setup job, a failed handshake/policy/permission step or a store-write failure returns
  false and publishes the reason. Only this action or a fresh installation creates the main
  Companion again after a removal; `DONE` never creates an externally removed placement
  automatically.

Common operations:

- `daemonCall(method, params)`: requires `DaemonRegistry.isConnected()`; a missing daemon, or a
  daemon answering `UNKNOWN_METHOD`/`UNAVAILABLE`, becomes `NEEDS_DAEMON` (`需要 daemon/暂不可用`).
- `updateState` persists the change (Primary) or applies it to the runtime state (a non-owning
  role) and pushes the derived policy soon; a store failure records `lastError`. `persistState` is
  the synchronous form used where the caller must not continue without the record (self update,
  display trial, log filter, app list blocklist).
- `updateConfig` persists a config change for the Primary, applies it to the runtime state for a
  non-owning role, pushes the device policy only for the Primary, and applies the log config. The
  Status page uses it for the `autoActivation` switch.
- `refresh`/`retryHandshake` re-run the daemon handshake.
- `stopDaemon` calls `system.stop` and publishes the disconnected state.
- `startVpn`/`disableVpn` implement the Primary switch; a non-Primary role returns without action.
  The disable path and restore contract are in [vpn-runtime.md](vpn-runtime.md).
- Display operations call `display.baseline/try/confirm/cancel`; the App persists the trial record
  through `beginDisplayTrial`/`confirmDisplayTrial`/`clearDisplayTrial` and clears it after a
  successful cancel.
- `installPackage`, `uninstall`, `updateSelf`, `removeCompanion`, `deleteManagedProfile` delegate to
  the package, update and removal owners and publish their messages. `updateSelf` updates the
  placements that exist (the managed App always and the main Companion only when it is installed),
  and `removeCompanion` records the setup intent before its call. `retryCompanionSetup` is the
  explicit setup retry described above.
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
5. for `PRIMARY` with no policy or permission failure, requests `companion.setup` when the recorded
   intent is `PENDING` and this process has not requested it: the request runs on the runtime scope
   and does not block the handshake or UI. An empty failure list records `DONE`; a failure or an
   uncertain reply keeps `PENDING`, publishes the error and is not retried in the same process. A
   handshake with a policy/permission failure or a version mismatch starts no setup request.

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

`StartupCoordinator.start` is once per process. For a role with `FORWARDER_VPN` it first installs
`ForwarderBackhaulRegistry.backhaul = ForwarderBackhaul { DaemonRegistry.isConnected() }`; the
registry's default backhaul returns false, and the install happens before the VPN service can start,
so a system-started companion service sees the same provider. It arms `ActivationController.start()`
for `ACTIVATION`, then waits for the first unlock (`UnlockState.runWhenUnlocked`); after the unlock
it calls `ActivationController.autoActivate()` for `ACTIVATION` and starts the role's watch.
Repeated boot/activity/accessibility entry points are no-ops.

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
`Settings.Secure.always_on_vpn_app`, the daemon backhaul and the service state, and applies
`VpnStartupPolicy.followForwarder(appPackage, alwaysOnPackage, consentPending, state,
daemonAvailable)`: while the daemon is unavailable it returns `STOP` for a live service and `NONE`
otherwise (never `START`); while the daemon is available it returns `START` when the App is
selected, consent is not pending and the service is not live, `STOP` when another package or none
is selected and the service is live, and `NONE` otherwise. The daemon is the backhaul that carries
the forwarder TUN to the managed core; without it no main-user TUN is established or kept. The
forwarder has no local profile or VPN intent decision. `VpnStartupPolicy.isLive` is `Running` or
`Starting`.

`BootReceiver` handles `ACTION_BOOT_COMPLETED` by calling `StartupCoordinator.start`; the App process
start already does this and the call is idempotent. The accessibility service triggers automatic
activation on connect and on `ACTION_USER_PRESENT` through `ActivationController`; the daemon-death
listener and the Companion launcher tap trigger it as well. There is no explicit cross-user boot
order: the Primary's boot arms only `CORE_VPN` and starts no daemon, policy push or main ensure; the
Companion's boot reads the mirror, marker and suppression after unlock; the daemon's bridge attach
can bring either App process up through `BridgeProvider`. The App declares no package-replaced
receiver; only `BOOT_COMPLETED` is declared.

## Activation

`ActivationController` is the Companion-side entry for automatic daemon activation through the
engineering-mode page. It exposes no listener or progress query; the Managed Primary's manual entry
is the Status page command.

- `autoActivate()`: requires `EngineerModeActivationService.current()`, role `COMPANION`, no
  connected daemon, unlocked screen, no `ActivationAttempts` mark for the current period, a
  managed-profile marker target from `CompanionTarget`, and no boot suppression. It reads the
  `AUTO_ACTIVATION_ENABLED_KEY` mirror; only `"1"` enables, and `"0"`, a missing value or any other
  value is disabled. The `AppConfig.autoActivation` default of true is the product intent the daemon
  mirrors; the Companion reads only the mirror written by the daemon's main ensure. It confirms no
  daemon is present for 3 s (no registry connection/attaching and `DaemonPresence.probe() == ABSENT`),
  then starts the activation service on the main thread. The conditions are rechecked before
  starting.
- `onUserPresent()` posts `autoActivate` at 0, 500 and 2000 ms.
- `start()` registers a daemon death listener that calls `autoActivate` when the daemon goes away.
  Accessibility service connect, `ACTION_USER_PRESENT`, daemon death, boot/unlock startup and the
  Companion launcher tap are the automatic triggers; `MainActivity` calls `autoActivate()` before it
  starts the `DockActivity` trampoline.
- `started()` and `finished(message)` log the service's progress and outcome; no activation progress
  or result is exposed to UI.
- Activation attempts are stored in device-protected SharedPreferences (`activation` /
  `attemptedPeriod`) keyed by `"<boot count>:<package lastUpdateTime>"`; the mark is written
  synchronously by `EngineerModeActivationService.startActivation` for an automatic activation only.
  The manual command and the removal operations do not write it. The mark is a separate file from
  `app-state.json`.
- Boot suppression compares `Settings.Global.BOOT_COUNT` with
  `tekit_auto_activation_suppressed_boot`; a missing, malformed or different value does not suppress.
  The target marker is parsed as a user id in `1..99999`; a missing or invalid marker means no target.

The Managed Primary's manual entry is the Status page action: it shows
`DaemonCommand.command(installedSourceDir, currentUserId())`, copies it to the clipboard and opens
the vendor engineering-mode page. It writes no script and no attempt mark and is not gated by the
marker; it is the only manual entry and there is no separate accessibility settings link.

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
- `finishActivation` calls `ActivationController.finished(message)`, which logs it, removes the
  daemon listener, and leaves the page when it is in front.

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
- The setup intent is product state with its own schema field: a fresh record is seeded `PENDING`,
  an existing record without the field upgrades to `DONE`, and the constructor default is `DONE`.
  The one-shot trigger is process-local and cleared by the explicit retry; the recorded intent is the
  cross-process fact. `removeCompanion` writes `REMOVED` before its daemon call and never reverts it
  on failure; `updateSelf` leaves the intent unchanged. The explicit Maintenance retry exists for
  every recorded intent (`PENDING` retry, `REMOVED` restore, `DONE` repair); it records `PENDING`,
  waits for an active handshake and runs one when needed, and setup is requested only after that
  handshake's policy push and permission read succeed. It is the only path that creates the main
  Companion again after a removal.
- `DaemonRegistry` reports attach/death once and keeps a superseded attachment for handoff; consumers
  must observe the registry rather than bind the daemon.
- `StartupCoordinator` is once per process; the `BootReceiver` call is idempotent. For
  `FORWARDER_VPN` it installs the daemon backhaul before the service can start, and the forwarder
  watch stops a live service and never starts one while the daemon is unavailable. The core watch
  retries while `vpnWanted` is true. A daemon available again resumes the forwarder follow of the
  main-user always-on selection.
- The Managed Primary's launcher opens the settings page; the Companion launcher calls
  `autoActivate()` and then starts its `DockActivity` trampoline; an Unsupported user opens nothing.
  The real dock UI exists only in the Managed Primary's `DockActivity`.
- The log buffer path, size and collectors share storage with the bootstrap; changes to the path or
  the file format require a migration and a matching bootstrap/release update.
- `ActivationAttempts` is keyed by boot count and package update time; the mark is written
  synchronously before the automation starts and only by an automatic activation. The manual
  Status command writes no script and no mark; the removal and setup operations do not write the
  mark either. `system.stop` writes boot suppression. There is no package-replaced product receiver;
  only `BOOT_COMPLETED` is declared.

## Code paths

| Path | Role |
| --- | --- |
| `app/.../TekitApplication.kt`, `RuntimeRole.kt` | Process entry, role resolution, runtime wiring |
| `app/.../ProductRuntime.kt` | Snapshot, state, setup intent/removal/retry, handshake, feature entry points |
| `app/.../MainActivity.kt`, `DockActivity.kt` | Launcher role table and the Companion dock trampoline / managed real dock |
| `app/.../DaemonClient.kt`, `DaemonRegistry.kt`, `DaemonPresence.kt` | Daemon transport and presence |
| `app/.../HandshakeSteps.kt`, `DaemonVersionCheck.kt` | Handshake decisions |
| `app/.../StartupCoordinator.kt`, `StartupTracks.kt`, `VpnStartupPolicy.kt`, `BootReceiver.kt` | Startup tracks and forwarder follow/backhaul |
| `app/.../ActivationController.kt`, `EngineerModeActivationService.kt` | Automatic activation and mirror read |
| `app/.../ActivationAttempts.kt`, `CompanionSuppression.kt`, `CompanionTarget.kt` | Activation state |
| `app/.../DaemonCommand.kt`, `protocol/.../DaemonLaunch.kt` | Direct daemon command |
| `app/.../logs/*` | Buffer, session, collector, view, content provider |
| `app/.../state/*` | Product state (see [state.md](state.md)) |
