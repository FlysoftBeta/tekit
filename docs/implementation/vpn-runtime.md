# vpn-runtime

Implementation contract for the device-side VPN: `TekitVpnService` core and forwarder states, TUN
creation, the mihomo kernel and second inbound, tokens, the connection-owner chain, reload, service
stop and the Primary's switch-off path. Platform constraints are in
[`primitives/05-state.md`](../primitives/05-state.md),
[`primitives/10-bridge.md`](../primitives/10-bridge.md) and
[`primitives/11-rewriter.md`](../primitives/11-rewriter.md). Device-only verification boundaries are
in [architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`TekitVpnService.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/TekitVpnService.kt),
[`VpnController.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/VpnController.kt),
[`VpnState.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/VpnState.kt),
[`VpnProcessMode.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/VpnProcessMode.kt),
[`VpnStateSource.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/VpnStateSource.kt),
[`ForwarderBackhaul.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/ForwarderBackhaul.kt),
[`CompanionTunPolicy.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionTunPolicy.kt),
[`CompanionTunChannel.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionTunChannel.kt),
[`CompanionOwnerBridge.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionOwnerBridge.kt),
[`ConnectionOwners.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/ConnectionOwners.kt),
[`LocalAdminController.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/LocalAdminController.kt),
[`ProfileStore.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/ProfileStore.kt),
[`MihomoRules.kt`](../../vpn/src/main/kotlin/app/tekit/vpn/MihomoRules.kt),
[`proxy/.../MihomoCore.kt`](../../proxy/src/main/kotlin/app/tekit/mihomo/MihomoCore.kt). The App's
startup and switch paths are in [app.md](app.md); the daemon's main-scope Ensure and restore are in
[daemon.md](daemon.md) and [removal.md](removal.md); rewriter routes are in
[rewriter-runtime.md](rewriter-runtime.md).

## Process mode and states

`VpnProcessMode.forwarder` is set by `TekitApplication` before the service starts: true for
`COMPANION` (forwarder), false for `PRIMARY`/`UNSUPPORTED` (core). It is process-wide and volatile.

`VpnState` (the only VPN state the App observes, published by `VpnController`):

| State | Meaning |
| --- | --- |
| `Stopped` | No service / ended without failure |
| `Starting` | A start is in progress |
| `Running(controller, secret, rewriterPort)` | Core: `controller = 127.0.0.1:9097`, the random secret, the rewriter port. Forwarder: `controller = "forwarder"`, `secret = ""`, `rewriterPort = 0` |
| `Failed(message)` | The start or service stop failed |

`KernelReloadState`: `Idle`, `Running`, `Succeeded`, `Failed(message)`. `VpnController` owns the
service actions: `start` sends `ACTION_START` to a foreground service, `stop` sends `ACTION_STOP`,
`reload` only for a running core and not while a reload is already running. `consentIntent` is
`VpnService.prepare(context)`. The worker dispatcher is one daemon thread named `tekit-vpn`.

`TekitVpnService.onStartCommand`:

- an unlocked-user check first: a service started before unlock calls `stopSelf(startId)` and
  returns `START_NOT_STICKY`;
- `ACTION_STOP`: stop the service, then `stopSelf`;
- `ACTION_RELOAD`: `reloadKernel()`;
- null intent, `ACTION_START` or `SERVICE_INTERFACE`: `enterForeground()`, then `bringUp()` and
  return `START_STICKY`;
- any other action: `START_NOT_STICKY`.

`onRevoke` tears down and stops; `onDestroy` tears down with the current failure and cancels the
service scope. The stop path is idempotent per state.

## Core bring-up

`bringUp` returns when the state is already `Running`; otherwise it sets `Starting` and for the core:

1. requires `VpnStateSource.current()` (the App-published `VpnConfig`);
2. requires a non-empty `BuildConfig.DEFAULT_REWRITER_PEM` (the private certificate is compiled in);
3. `ProfileStore(context).prepare()` creates the device-protected `files/mihomo` and `ui`
   directories;
4. `UiAssets.install(this)` installs the metacubexd dashboard files;
5. creates the `Rules` table with the current policy snapshot and the Android mock assets, and a
   `RewriterServer` with the certificate, `RewriterMode.CONNECT`; starts it on an ephemeral loopback
   port;
6. reads the mihomo profile (`ProfileStore.read()`, default profile when absent), generates a random
   16-byte hex controller secret, and applies `findProcess` to the owner resolver;
7. builds the top-level TUN and takes the optional companion TUN lease;
8. calls `MihomoCore.start(homeDir, profile, CoreOverrides)`, then publishes `Running` and starts the
   companion TUN watcher.

`CoreOverrides`: `tunFd` (detached VpnService TUN), `rewriterPort`, `rewriterRules` (rendered host
patterns), `controller`, `secret`, `uiDir`, `findProcess`, `forwardTunFd?` (detached companion TUN).
The native kernel owns the detached descriptors after `MihomoCore.start`; on a start failure the
service closes descriptors that never reached the native call. The TUN descriptor is removed from
the ParcelFileDescriptor with `detachFd()` and adopted by the kernel.

`establishTun` builds a non-blocking TUN with session `tekit`, MTU 9000, addresses `172.19.0.1/30`
and `fdfe:dcba:9876::1/126`, routes `0.0.0.0/0` and `::/0`, DNS `172.19.0.2`, metered false on
Android 10+, and `addDisallowedApplication("app.tekit")` so tekit's own sockets do not loop into the
tunnel. A null `establish()` is `VPN permission was revoked`.

`VpnConfig` is the immutable snapshot published by `ProductRuntime`:

| Field | Source |
| --- | --- |
| `findProcess`, `blockTelemetry`, `useLocalPolicy`, `localPolicy` | `AppConfig` |
| `hiddenPackages`, `managedApps` | `AppState.managedApps` (+ process-local `PendingInstalls`) |
| `pendingInstalls` | `PendingInstalls.snapshot()` |

`VpnConfig.toPolicy()` adds tekit itself, trims, drops blanks and de-duplicates. The rewriter reads
the policy per request, so `blockTelemetry`/`useLocalPolicy`/`localPolicy` changes need no restart.
`findProcess` is applied at core start and reload only. `VpnStateSource` holds the current snapshot
and is the VPN's only source of App settings; the service never reads `app-state.json`.

## Forwarder bring-up and offer loop

The Companion forwarder's TUN has no handler without the daemon, so the forwarder requires the
daemon backhaul: `ForwarderBackhaulRegistry.backhaul` defaults to `isAvailable() = false`, and
`StartupCoordinator.start` installs `ForwarderBackhaul { DaemonRegistry.isConnected() }` for the
`FORWARDER_VPN` track before the VPN service can run (including a system-started always-on service).
The service checks the backhaul before creating a forwarder TUN and again after establishing it.
When the backhaul is absent it creates no TUN (an already established TUN is closed),
`VpnController.ended(null)`, removes the foreground notification and stops the service; it does not
publish `Running` or offer a descriptor.

`bringUpForwarder` establishes the main-user TUN, creates a random UUID token, stores both, publishes
`Running("forwarder", "", 0)` and starts the offer loop. It starts no mihomo kernel, no rewriter, no
owner resolver and no local-admin window, and it does not read the local profile or `vpnWanted`.

The offer loop runs on `Dispatchers.IO`:

- every iteration checks the backhaul; when it is unavailable the service stops itself, so the stop
  path withdraws the descriptor instead of leaving a TUN without a handler;
- while the channel registry has no channel it backs off from 5 s doubling to 60 s;
- it calls `channel.offer(tun, token)`; success resets the interval and waits 5 s; a failure checks
  the backhaul, stops the service when it is unavailable, otherwise backs off;
- the service's own `forwarderTun`/`forwarderToken` stay until the service stops.

The stop path cancels and joins the offer job first, then calls `channel.withdraw()` when a local TUN
exists, then closes the service's own TUN and publishes the end state. A failed withdraw after the
daemon is gone still closes the local TUN. The daemon-side offer/take/withdraw and token rules are in
[bridge.md](bridge.md).

The Companion's forwarder follow watch treats the daemon as required: while it is unavailable a live
service is stopped and no start is attempted; when the daemon returns the watch follows the main
user's always-on selection again. The forwarder has no target of its own: the daemon it offers the
TUN to is fixed to its managed target, and the forwarder has no main-user fallback. After
`managedProfile.delete` the main Companion stays installed but has no daemon backhaul, so no
main-user TUN is kept.

## Second TUN inbound and companion polling

The core takes one companion TUN lease before starting (through `CompanionTunChannelRegistry`, off
the worker thread); the lease's descriptor is detached into `forwardTunFd` and its token is recorded
as `forwardTunToken`. A successful start with no lease has no second TUN.

While the core runs, a watcher samples the channel every 2 s (backoff to 60 s while the channel is
unavailable). It calls `channel.take()` on the IO dispatcher, so a synchronous binder call does not
block the VPN worker. `companionTunAction(currentToken, sample)` decides:

| Sample | Current token | Action |
| --- | --- | --- |
| `Unavailable` | any | `Keep` |
| `Absent` | none | `Keep` |
| `Absent` | present | `Detach` |
| `Offered(token)` | none | `Attach` |
| `Offered(token)` | same token | `Discard` (close the duplicate) |
| `Offered(token)` | different token | `Replace` |

`applyForwardTun` re-reads the profile, detaches the new descriptor and calls `MihomoCore.start`
with the running overrides plus `forwardTunFd`; the top-level TUN, rewriter port, controller and
secret stay the same. A same-token offer is closed without reloading. A `Detach` re-applies the
profile with no second TUN. The mihomo inbound name is `companion-tun`.

## Connection-owner chain

`ConnectionOwners` implements `ConnectionOwnerResolver` and is registered as `MihomoCore.ownerResolver`
while `findProcess` is true; clearing it closes the resolver and unregisters the package-change
receiver. It resolves an owner uid:

- below Android 10: `ProcNetSockets.ownerUid(protocol, source)`;
- Android 10+: `ConnectivityManager.getConnectionOwnerUid(protocol, source, target)`;
- maps the uid's app id to a package name or `sharedUserId`; when several packages share the uid the
  shared user name is used;
- caches the table and drops it on package add/remove/replace/change.

`resolve(protocol, source, target, inboundName)` routes by mihomo inbound: `companion-tun` asks the
App-installed `CompanionOwnerBridge` (`CompanionOwnerBridgeRegistry`); every other inbound resolves in
the current (managed) user. The app-side bridge calls the daemon's typed owner lookup, which asks
the main-user App's bridge provider. A missing bridge, unknown owner, refusal, missing companion
session, failure or timeout answers unknown; there is no fallback to the managed-user resolver. The
provider, daemon and client contracts are in [bridge.md](bridge.md).

## Reload

`VpnController.reload` ignores the forwarder; for a core it requires `Running` and no reload in
progress, sets `KernelReloadState.Running`, sends `ACTION_RELOAD`, and maps a start failure to
`Failed`. `reloadKernel` in the service reads the current `VpnConfig`, re-reads the profile, applies
the `findProcess` setting, calls `MihomoCore.start` with the running overrides (new `findProcess`),
and publishes `Succeeded` or a failure message. The TUN descriptors, controller, secret, rewriter
port and second TUN attachment stay unchanged across a reload. The config page's mihomo profile edits
are picked up by the next reload or service start.

## Owner and local-admin interactions

`LocalAdminController` owns a five-minute window. The App's Device page activates it before opening
the OEM MDM admin login; the verify-code rewrite callback calls `onCheckServed`, which closes the
window and cancels its timer. The VPN service adds `LocalAdminController.active` to the policy
snapshot per request and closes the window when the service stops. The timer uses an injectable
window and is invalidated by a generation counter when a later activation or close occurs.

The OEM admin login is started through the daemon's `system.startActivity` (`am start -W --user
<target>`) because the VPN process cannot start an activity; the local-admin window must be open
before that call so the login's first requests are answered locally. A forwarder has no local-admin
window.

## Switch-off and restore interaction

The Primary's VPN intent is `ProductRuntime.vpnWanted`, persisted as `AppState.vpnWanted`. Turning
the switch off (`disableVpn`):

1. returns if the role is not `PRIMARY` or no daemon is connected;
2. sets `vpnWanted = false` before any call so the core watch stops starting the service;
3. sends `system.policy` with `vpnEnabled = false`;
4. calls `vpn.restore`;
5. if the result has failures, restores the enabled policy and reports the concatenated failure
   messages; the switch remains on;
6. if `vpnWanted = false` cannot be persisted, restores the enabled policy and leaves the service;
7. only after an empty failure list and a successful persist, stops the service.

`vpn.restore` is the daemon's one-shot main-scope operation; its failures carry only
`{error: RpcError}`, and the private stage (`ALWAYS_ON`, `APP_OPS`, `CONFIRM_DIALOG`) is not part of
the wire result. It restores the main user's always-on VPN selection when tekit is the package,
restores the App and mdmservice `activate_vpn` app ops to default, and restores the VPN confirmation
dialog component. The Ensure engine does not run this restore; it only writes the desired state
while `vpnEnabled` is true. The exact restore items and failure handling are in
[daemon.md](daemon.md) and the main-side cleanup order is in [removal.md](removal.md).

Main-scope operations that touch the same settings are serialized by the daemon's exclusive gate
(`vpn.restore`, `system.policy`, `companion.setup`, `companion.remove`, `managedProfile.delete` are
all exclusive). `companion.remove` runs the same `VpnRestore` then `display.cancel`;
`managedProfile.delete` stops the main Ensure engine before clearing the main auto-activation
mirror. The display trial and the VPN restore are separate one-shot operations in that scope.

## Companion setup protection window

`companion.setup` runs a one-shot setup protection window outside DevicePolicy and outside
`vpn.restore`. Before any device write, it captures the main Private DNS (`private_dns_mode`,
`private_dns_specifier`) and the main VPN protection values (always-on app and lockdown, the VPN
confirm-dialog component state, the mdmservice main-user UID and its `activate_vpn` AppOp mode) and
writes them to the daemon operation journal
`Settings.Global.tekit_companion_setup_journal` in the main-user settings scope. A failed journal
write stops before the protection/DNS writes; the journal format and read-back window are in
[daemon.md](daemon.md).

The window then clears the main always-on VPN selection and lockdown, disables the VPN confirmation
dialog (`com.android.vpndialogs/.ConfirmDialog`; a missing package is ignored), sets mdmservice's
`activate_vpn` AppOp to ignored while it is installed, forces Private DNS to the loopback resolver
(`private_dns_mode = hostname`, `private_dns_specifier = 127.0.0.1`), kills mdmservice by its exact
main-user UID and waits for it to restart under that resolver (bounded 20 s). While the window is
active the setup writes the self row, installs or registers the main Companion, and verifies the
recorded main policy: accessibility, the Assistant entry, the main package build, and, while the
policy keeps the VPN enabled, the App's `activate_vpn` AppOp allowed, always-on app `app.tekit`,
lockdown `1`, the confirmation dialog disabled and mdmservice's AppOp ignored.

Cleanup restores the captured Private DNS when the DNS write was attempted, restores the captured
always-on, confirm-dialog and mdmservice AppOp values when protection was attempted unless a
VPN-enabled post-install proof verified the protection, restarts mdmservice for the captured UID
under the restored DNS, clears the journal only after those restores succeeded, and restarts the
main ensure loop when the main Companion is installed. A restore or clear failure keeps the journal
and is reported; the setup does not roll back a completed row or install.

The next `companion.setup` reads the journal before any new capture: it restores the recorded
Private DNS, VPN settings (always the captured values) and mdmservice for the recorded UID, attempts
all three restore steps, and clears the journal only when all succeed. A failed restore or clear
keeps the journal and stops the run before a new capture or device write; a malformed journal is an
`INTERNAL` failure. Recovery is a next-setup recovery, not a daemon-start recovery. The journal is
transient operation recovery in the main-user settings scope, not product state and not a daemon
product file; the daemon still persists no product file.

The window applies tekit's own VPN gates, the loopback Private DNS and the exact-UID mdmservice
restart. It does not force-stop an arbitrary third-party VPN; the loopback DNS is a best-effort
offline window for asynchronous OEM activity, not device-level network isolation.

## Service stop

- Core: close the local-admin window, cancel the companion watcher, clear the tracked token, stop
  mihomo (`MihomoCore.stop()` closes its TUNs), close the rewriter server, close the connection
  owner resolver, publish the end state, remove the foreground notification.
- Forwarder: cancel/join the offer job, withdraw the TUN from the daemon when a local TUN exists,
  close the service's own TUN, publish the end state, remove the foreground notification. A missing
  daemon backhaul stops the service through this path; a failed withdraw still closes the local TUN.
- Both run on the VPN worker; `onDestroy` passes the current `Failed` state when present.
- The notification channel is `vpn`; the foreground notification id is 9097; Android 14+ uses
  `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`.

## Upgrade notes

- The TUN descriptor is detached into native ownership; a failed native start closes descriptors
  that did not reach it. A new descriptor path must preserve detach/close ownership.
- The companion TUN token is the identity of the offered TUN and is replaced together with the
  descriptor. Reusing a token for a different TUN makes the core discard the new descriptor; a new
  forwarder TUN needs a new token.
- `VpnProcessMode.forwarder` is set before the service starts. A process-role change must not rely on
  a late assignment after `startForegroundService`.
- The rewriter certificate is compiled into `BuildConfig.DEFAULT_REWRITER_PEM`; a missing certificate
  fails core start and the probe reports `Uncertain`. The host rewriter uses the same PEM and must be
  shipped with it (see [release.md](release.md)).
- The top-level TUN excludes `app.tekit`; remove that exclusion only together with the rewriter's
  loop avoidance and the connection-owner routing.
- `findProcess` is applied at start and reload. Other policy switches reach the rewriter per request.
- `vpn.restore` is a main-scope one-shot; `vpnEnabled` is the Ensure gate and does not itself clear
  the always-on selection, app ops or confirm dialog. A new VPN gate belongs to an Ensure ensurer;
  a one-shot cleanup belongs to `VpnRestore`. The setup protection window is a third, setup-only
  one-shot path owned by `companion.setup`, not an Ensure ensurer and not `vpn.restore`.
- The forwarder requires `ForwarderBackhaulRegistry.backhaul`; any process that can start the
  Companion service must have the daemon backhaul installed by `StartupCoordinator.start` before the
  service can run. A missing backhaul must create no forwarder TUN and stop a live forwarder;
  following the main-user always-on selection continues once a daemon is available. This dependency
  is what makes a retained main Companion inert after `managedProfile.delete`.
- The setup operation journal key, format and restore rules are a compatibility contract between a
  setup run and the next setup's recovery. A journal write failure stops before every device write;
  a failed restore or clear keeps the journal and stops before a new capture; only a
  VPN-enabled-and-verified post-install proof keeps the captured VPN settings. The loopback Private
  DNS is a best-effort offline window, not a hard network isolation, and no arbitrary third-party
  VPN is force-stopped.
- The second-TUN action table is pure and shared with tests; changing token semantics changes the
  daemon offer/take contract in [bridge.md](bridge.md).

## Code paths

| Path | Role |
| --- | --- |
| `vpn/.../TekitVpnService.kt` | Service, core/forwarder bring-up, polling, reload, service stop |
| `vpn/.../VpnController.kt`, `VpnState.kt` | App-facing actions and state flows |
| `vpn/.../VpnProcessMode.kt` | Process mode flag |
| `vpn/.../ForwarderBackhaul.kt` | Forwarder daemon-backhaul contract and default-deny registry |
| `vpn/.../VpnStateSource.kt`, `app/.../VpnConfigMapping.kt` | Published VPN config |
| `app/.../VpnStartupPolicy.kt`, `app/.../StartupCoordinator.kt` | Forwarder follow, backhaul install and service start/stop |
| `daemon/.../system/VpnRestore.kt`, `daemon/.../companion/CompanionSetup*.kt` | One-shot restore and the setup protection window |
| `vpn/.../CompanionTunPolicy.kt`, `CompanionTunChannel.kt`, `CompanionOwnerBridge.kt` | Second TUN decisions/channels |
| `vpn/.../ConnectionOwners.kt`, `ProcNetSockets.kt` | Owner resolution |
| `vpn/.../LocalAdminController.kt` | Local-admin window |
| `vpn/.../ProfileStore.kt`, `MihomoConfigStore.kt`, `MihomoRules.kt`, `UiAssets.kt` | Profile, config tree, host rules, dashboard |
| `proxy/.../MihomoCore.kt`, `proxy/src/main/go/*` | Native kernel boundary |
| `daemon/.../CompanionTun.kt` | Held TUN store |
