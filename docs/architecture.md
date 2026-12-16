# tekit architecture

Current design of this tekit project: one APK installed in the main user and the managed profile,
one uid-1000 `app_process` daemon for a target user, and a shell-side bootstrap helper. Contracts
are in [contracts.md](contracts.md); install and boot-host details are in
[bootstrap.md](bootstrap.md); release and upload steps are in [release.md](release.md).

## Primitive reference

[`primitives/`](primitives/README.md) is the OEM/Android capability reference the daemon, bootstrap
and rewriter are built on: external providers, mdmservice, install sessions, the OEM API signature,
device-state keys, the vendor engineering mode, hidden-API stubs, managed-profile user APIs,
rewriter routes and certificates, the system Context, the bridge, and the SELinux boundary. It documents the platform primitives, not
this project's own decisions; process roles, wire contracts and state ownership stay in this
document and [contracts.md](contracts.md).

## Processes and roles

| Role | Process / entry | UID | Started by | Owns |
| --- | --- | --- | --- | --- |
| App | `app.tekit`, `TekitApplication` / `MainActivity` / `DockActivity` / `SettingsActivity` / `InstallActivity` / `EngineerModeActivationService` | app UID | launcher, assistant, bootstrap `am start` in the managed profile, boot receiver, accessibility bind, daemon bridge open | per-user `app-state.json`, derived runtime role, Primary UI, bridge provider, manual activation command, Companion automatic activation, the Managed Primary's core VPN/rewriter/proxy runtime and the Companion's main-user forwarder, network, logs; the Managed Primary is the VPN source of truth |
| `tekit-daemon` | `app_process` with `--nice-name=tekit-daemon`, `app.tekit.daemon.DaemonMain boot\|daemon <userId>` | 1000 | the first bootstrap's engineering-mode command with target=managed, the manual activation command on the Status page, the Companion automatic activation, or its own update/restart path | the target user's Primary session and, for a non-main target, the main-user Companion session; system services, OEM providers, installs, profile lifecycle, policy, display, recents/usage, log pipes, teardown |
| `tekit-adb` | `app_process` with `--nice-name=tekit-adb`, `app.tekit.adb.BootstrapMain` | 2000 | `boot/installer` over adb | self `APP_INFO` row via the engineering-mode shell, install whitelist, App installs in the main user and the managed profile, profile helper setup, managed App storage/VPN AppOp before managed Primary start, managed daemon start, main Companion storage/VPN/accessibility, installer appConfig extra |

The App's `RuntimeRole` is separate from these process roles: it classifies one App process as a
Primary non-main App, a main-user Companion or an Unsupported non-main process. It is derived from
the process user and the public profile list, and is not persisted; see
[App runtime role](#app-runtime-role).

The VPN roles follow the App split. The Managed Primary owns the VPN profile, rules, rewriter, master
switch and the single mihomo core; its own `VpnService` serves the managed user in the core mode.
The Companion is a daemon-like role in the main user, not an independent product App: its
process-level `VpnProcessMode` selects the forwarder. It has no VPN profile, rules, rewriter or
switch; it establishes the main-user TUN, offers that descriptor to the daemon and follows the
main user's always-on VPN selection. The Companion forwarder tags each TUN it establishes with a UUID
token and re-offers the same token every 5 s; the daemon holds the descriptor with that token, keeps
the held descriptor for a same-token offer and replaces it for a different token. The Managed
Primary takes that lease into its core and adds the descriptor to the same mihomo core as a second
TUN inbound; a different token replaces the second TUN while the top-level TUN, rewriter, controller
and secret stay. Connection-owner lookups for that second TUN go from the Managed core through the
App-installed `CompanionOwnerBridge` and the daemon's typed `resolveCompanionOwner` to the Companion
App's `resolveOwner` provider method, which resolves with the main-user `ConnectionOwners`; the
result returns through the daemon to the Managed core. Merged dual-end VPN state/UI is not
implemented; real-device token replacement, daemon reconnect, descriptor lifetime and the two-end
forwarder/core path are not verified. Without a Companion the Primary's core runs independently for
the managed user, but the main user has no VPN.

Host-side boot and release tooling (`boot/installer`, `boot/rewriter`,
`tools/release/package.js`) run on the build machine, not on the device.

The App and the daemon run from the same APK: `CLASSPATH` points at the installed APK and the main
class selects the entrypoint. `DaemonMain` accepts exactly `boot <userId>` or `daemon <userId>`:
both arguments are required, an unknown mode or an invalid user id exits 1, and both entrypoints
build the same runtime and run the same idempotent startup. The manual command on the Status page
always sends `boot` and the App's current user
([`DaemonCommand`](../app/src/main/kotlin/app/tekit/DaemonCommand.kt)); the App delegates its
builder to [`DaemonLaunch`](../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt), which
the bootstrap uses for the managed user and the Companion automatic activation uses with the
marked managed-profile user. `update.install` and
`system.restart` spawn `daemon` for the daemon's current target.
[`daemonProcessArguments`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt) builds that
argv with the target user as its last argument. A daemon instance serves one target user: its
primary bridge opens that user's provider and validates the reply against that user, and a
non-main target also opens the main-user companion bridge (see
[App ↔ daemon bridge](#app--daemon-bridge)).

`tekit-daemon` startup order
([`DaemonRuntime.start`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt)):

1. `setsid`, `Looper.prepareMainLooper`, set the process name (in `DaemonMain`).
2. Bind the abstract-socket instance lock. If another instance holds it, compare its target user and
   version with this start; take the instance over or ask the holder to attach again and exit 0 (see
   [Instance handoff](#instance-handoff)). A different target, including a holder that does not
   answer the target query, takes the instance over.
3. Best-effort `CgroupDetach` into a sibling group named `tekit-daemon`; failure only means the
   daemon keeps the launcher's lifetime.
4. `ActivityThread.systemMain().getSystemContext()`; failure is fatal.
5. Build the provider, settings, catalogue, helper-policy, AppOps, display, task and login
   primitives, register handlers, start the bridge attach loop and enter `SERVING`.
6. On every App attach, `BootCoordinator` asserts the self MDM row and the install whitelist and
   requests the OEM catalogue refresh when the target is the main user. It measures the display
   baseline once per process only for a main target. Bridge, settings, package, installer, task,
   usage and activity-start calls use the target user, except the main-user Ensure PolicyScope;
   display methods select the target display for a main target and the main display otherwise (see
   [Display density](#display-density)). MDM providers, the catalogue and main-user install/uninstall
   remain on user 0.
7. The Ensure engine follows the target. A main target starts the target-user `EnsureEngine` on the
   first attach: target settings and packages, the primary session's App UID, and the Assistant
   ensurer. Its loop starts at attach with the default policy and uses the policy pushed by
   `system.policy`. Another target creates `mainEnsureEngine` on primary attach: main-user settings
   and packages, the companion session's App UID or the `app.tekit` UID resolved in the main user,
   the shared AppOps and helper policy, with the Assistant ensurer excluded. That engine's loop
   starts on the first `system.policy`; the pushed policy is applied before the loop starts, so the
   default policy does not write the main user's settings. `system.permissions` reads the snapshot
   and does not start the loop; a `system.repair` call before the first `system.policy` runs a pass
   with the default policy. The managed Primary's attach handshake pushes `system.policy` and reads
   `system.permissions`, while the main Companion handshake sends neither. When the target is not
   the main user, the main-user engine does not write that target user's settings.

### Main-user target scope

A daemon's target user bounds the operations that run only in the main-user scope and selects the
display used by the display methods. The handlers for `teardown` and `update.install` call
[`DaemonRuntime.requireMainTarget`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt),
which refuses a non-main target with `PERMISSION_DENIED` before the operation runs; the refusal
names the operation and the daemon target;
[`MainScopedMethods`](../daemon/src/main/kotlin/app/tekit/daemon/MainScopedMethods.kt) holds the
list. `vpn.restore` is outside that list: the primary session may call it on a managed target and
it acts on the main user. `display.baseline`, `display.try`, `display.confirm` and `display.cancel`
are also outside that list and are served from the primary session on every target (see
[Display density](#display-density)). `system.stop`, `system.restart`,
`system.reboot`, `system.startActivity`, `profile.*`, `mdm.*`, `ifly.login`, tasks and usage keep
their own target rules. `profile.installSelf` is outside this rule and remains subject to the
profile handlers' own main-target requirement.

`system.policy`, `system.permissions` and `system.repair` select the Ensure engine by the daemon
target instead of applying a target guard: a main target uses the target-user engine, another
target uses `mainEnsureEngine`, created on primary attach, and a missing engine is
`UNAVAILABLE`. On a managed target these three methods serve the main user's policy and four-gate
permission snapshot; the display methods address the main display; `teardown` and `update.install`
are refused; the primary session's `vpn.restore` serves the main user and is accepted. The primary session's UID
may call every generic method; the companion session's generic allowlist is `system.hello` and
`system.status`. The typed companion TUN descriptor methods are the explicit descriptor exception:
`offerCompanionTun` carries the token and accepts the companion session, `takeCompanionTun` accepts
the primary session and `withdrawCompanionTun` either; they are not generic methods and do not take
the exclusive gate (see
[Session authorization](contracts.md#session-authorization)). The typed `resolveCompanionOwner`
method is the owner-lookup exception: only the primary session may call it, it requires a companion
session, and a denial, missing companion session or missing result returns null.

There is no request-scoped main session or explicit main-scoped RPC; the daemon target alone selects
the Ensure engine and decides the main-target-only handlers (`teardown` and `update.install`).
`vpn.restore` is a fixed main-user operation and does not change the daemon target. The main-user
Companion session does not carry a main scope to a daemon targeting another user. The managed target's settings are not
written by `mainEnsureEngine`; the target-user engine for a main target keeps the Assistant
ensurer, while the main-user engine excludes it. The VPN split has the Managed Primary as the single
owner of the profile, rules, rewriter and switch with one mihomo core; it starts its core VPN
independently and takes the main-user TUN lease from the daemon. The Companion's forwarder creates a
new UUID token when it establishes a TUN and offers the descriptor with that token while the main
user's always-on selection names `app.tekit`; its session does not expose a VPN switch or policy.
The daemon keeps the held descriptor for a same-token offer and replaces it for a different token;
the core replaces its second TUN for a different token and closes the duplicate for the same one.
For the second TUN's owner lookups, the primary session calls the typed `resolveCompanionOwner`
method, which requires the companion session and asks the main-user provider's `resolveOwner`; the
Companion resolves the connection with its main-user `ConnectionOwners` and the daemon returns the
package to the Managed core. Merged dual-end VPN state/UI is not implemented; real-device token
replacement, daemon reconnect, descriptor lifetime and the two-end forwarder/core path are not
verified.
Teardown and self-update through a managed-target daemon, profile self-management and old main-user
import are not implemented. The Managed Primary's core `VpnService` serves the managed user and is
outside this main-user scope.

The daemon has no boot service and no root. The first bootstrap starts it through the engineering
mode with target=managed; after that, the Companion automatic activation, the manual
engineering-mode command on the Status page and the daemon's own update/restart path are its
starts.

## First bootstrap

The first install is driven by the host installer (`boot/installer`). The App has no in-app
first-run bootstrap or onboarding flow and imports no main-user data. `tekit-adb` runs as uid 2000
and performs the device side:

1. It reads the pushed APK metadata with the shell `PackageManager`, writes
   `/sdcard/tekit/row.sh`, submits `/system/bin/sh /sdcard/tekit/row.sh` on the engineering-mode
   page as uid 1000 and waits for `/sdcard/tekit/row.status` to report `rc=0 present=yes`. It then
   merges `app.tekit` into the global `install_whitelist`.
2. It installs the App into the main user with a shell-owned PackageInstaller session, then writes
   the main user's system packages to `/sdcard/tekit/system-packages.txt`.
3. It writes `/sdcard/tekit/profile.sh`, which runs the uid 1000
   [`ProfileSetupMain`](../daemon/src/main/kotlin/app/tekit/daemon/ProfileSetupMain.kt) from the
   installed main-user App APK. The helper creates or adopts the managed profile under the
   `Settings.Global.tekit_managed_profile_user` marker and writes `profile.result`
   (`userId=<id>` or `error=<reason>`). The helper sets no profile owner and never queries the
   owner.
4. It installs the same APK into the managed user with another shell-owned PackageInstaller
   session targeting that user. This install writes no MDM row and sends no OEM refresh; it reuses
   the global install whitelist. It reads the managed source directory from that user's package
   view, grants the managed App both storage permissions, and grants its `app.tekit` UID the
   `android:activate_vpn` AppOp before the managed Primary starts.
5. It starts `app.tekit/.SettingsActivity` in the managed user with `--user <id>` and the
   installer appConfig extra, then submits the direct `DaemonLaunch` command on the engineering
   mode with target=managed and waits for `pidof tekit-daemon`. The managed Primary is the only
   App process with UI. The AppOp grant is the shell's VPN setup: the managed user's
   `VpnService.prepare` consent intent is checked by the App and is not granted by the bootstrap.
6. It grants the main Companion storage permissions, allows `android:activate_vpn`, enables the
   accessibility service, verifies the package and deletes the pushed APK. The main Companion is
   installed but not started by the bootstrap; after the daemon's primary session is published its
   companion bridge opens the main-user provider and can start the Companion process. The same
   main-user BridgeProvider also serves the daemon's `resolveOwner` connection-owner lookups.

The host `install` phase verifies the main-user version, reads the positive marker, and checks
`app.tekit` in the managed user; the `daemon` phase observes the managed-target process. The
engineering-mode channels, marker conflict rules and failure details are in
[bootstrap.md](bootstrap.md).

## Module graph

`settings.gradle.kts` includes:

```text
app -> protocol, bridge, activation, adb, daemon, vpn, proxy
daemon -> protocol, bridge, hidden-api (compileOnly)
adb -> activation, protocol, hidden-api (compileOnly)
vpn -> rewriter (api), proxy, protocol
rewriter -> okhttp (api), protocol
```

| Module | Package | Responsibility |
| --- | --- | --- |
| [`protocol`](../protocol/build.gradle.kts) | `app.tekit.protocol` | Pure JVM: `Endpoints`, `Methods`, strict DTOs, frames, error vocabulary, handler dispatch |
| [`hidden-api`](../hidden-api/build.gradle.kts) | `android.*` | Compile-only stubs of `ServiceManager`, `IActivityManager`, `IActivityTaskManager`, `IContentProvider`, package installer/manager interfaces, `IWindowManager`, `UiAutomation`, `SystemProperties` |
| [`bridge`](../bridge/build.gradle.kts) | `app.tekit.bridge` | The two AIDL interfaces |
| [`activation`](../activation/build.gradle.kts) | `app.tekit.activation` | Pure-Kotlin UI tree model, `EngineerModeAutomator` and the accessibility/`UiAutomation` adapters |
| [`daemon`](../daemon/build.gradle.kts) | `app.tekit.daemon` | Runtime, lifecycle, bridge, system primitives, MDM catalogue, Ensure, install, update, profile, teardown, log pipes |
| [`adb`](../adb/build.gradle.kts) | `app.tekit.adb` | `BootstrapMain`, APK metadata, self-row command, shell-owned installer/settings/AppOps, `am` runner |
| [`app`](../app/build.gradle.kts) | `app.tekit` | Compose UI, product runtime, state, daemon client, activation components, bridge provider, dock entry, logs |
| [`vpn`](../vpn/build.gradle.kts) | `app.tekit.vpn` | `VpnService`, TUN, controller state, mihomo profile/config store, connection owners, local-admin window |
| [`rewriter`](../rewriter/build.gradle.kts) | `app.tekit.rewriter` | CONNECT/transparent HTTP rewriter, TLS certificate selection, rules and response rewrites |
| [`proxy`](../proxy/build.gradle.kts) | `app.tekit.mihomo` + Go | Vendored mihomo kernel built into `libmihomo.so`; JNI Kotlin facade |
| [`okhttp`](../okhttp/build.gradle.kts) | OkHttp 5.5.1 fork | Vendored OkHttp without the certificate blocklist; used by the rewriter. Library, not a product layer |
| [`boot`](../boot/README.md), [`tools`](../tools) | host | Pure-JS installer and rewriter, `tools/release/package.js` |

## App ↔ daemon bridge

The daemon reaches the App; the App never binds it. The App exports a ContentProvider with
authority `app.tekit.bridge` ([`BridgeProvider`](../app/src/main/kotlin/app/tekit/BridgeProvider.kt)).
Only uid 1000 may call its `attach`, `profileOwner` and `resolveOwner` methods. Each bridge opens
the provider for one App user through `IActivityManager.getContentProviderExternal`, sends its
`IDaemonService` binder,
pid, uid and protocol version, and receives the package binders, the `window`, `activity_task`
(Android 10+) and `usagestats` binders, the App APK metadata, and the App's own user. The reply's
user must equal that bridge's expected user; a reply for another user is rejected, and a reply
without the user key is a `PROTOCOL` failure. The primary bridge opens the provider in the daemon
target user and expects that user's App. When the target is not the main user, the daemon also owns
a companion bridge that opens the main-user provider and expects the main-user App; a target=main
daemon has no companion bridge. Opening a provider starts that user's App process when needed. The
companion bridge starts only after the primary session is published, so a companion session implies
that the Primary is connected.

The `profileOwner` query asks the App for one profile user's owner; it is used when the daemon's own
`DevicePolicyManager` cannot answer, and its reply distinguishes a known owner (present or absent)
from a failed query. The App keeps the
daemon binder in
[`DaemonRegistry`](../app/src/main/kotlin/app/tekit/DaemonRegistry.kt), links death on both sides,
and falls back to a superseded attachment while a handoff is in progress. The daemon publishes the
primary session only in `DaemonRuntime`: `onAppAttached` builds the target-user and main-user package
and installer wrappers and sets `session`; `onAppDetached` withdraws it. The companion session is
published separately by `onCompanionAttached` and withdrawn by `onCompanionDetached`; it neither
replaces the primary session nor publishes packages, the installer, Ensure or first-session
completion. The daemon's first-session wait is the primary session. Both bridges carry the same
daemon binder, and shutdown and exit stop both.

Only a caller whose UID matches an attached App session may call the daemon. `DaemonServer` resolves
the caller against the primary and companion sessions, refuses a UID that matches both or neither,
keeps every generic method for the primary session and limits the companion session's generic
allowlist to `system.hello` and `system.status` (see
[Session authorization](contracts.md#session-authorization)). The typed companion TUN methods are
the explicit descriptor exception to that generic allowlist; the primary-only typed owner lookup is
described below. Every generic reply is a JSON frame on the one-shot callback; the method table,
attach keys and frame shapes are frozen in
[contracts.md](contracts.md).
Every generic call is `oneway`; work runs in the daemon's IO coroutine scope, not on the binder
thread. The synchronous AIDL transactions are `openTaskSnapshot`, `takeCompanionTun` and
`resolveCompanionOwner`.

FD rules: the App owns a descriptor until the call, then closes it; the daemon closes its received
descriptor after the handler and before the reply; handlers that read an upload use a duplicate, so
each descriptor has exactly one close on each side. A log stream sink transfers ownership to the
stream once accepted.

The companion TUN channel is a typed AIDL path outside the generic dispatcher and exclusive gate.
`offerCompanionTun(token, in PFD, callback)` accepts only the companion session; the daemon keeps
one descriptor and its token. A same-token offer closes the new duplicate and keeps the held
descriptor; a different token replaces the held descriptor and closes the old one; with no held
descriptor it stores the offer. `takeCompanionTun(out PFD[])` accepts only the primary session,
takes a one-element output array, returns a new duplicate and a `CompanionTunTake` frame result with
the token, and leaves the daemon's hold in place; it reports `NOT_FOUND` when no descriptor is held.
`withdrawCompanionTun` accepts either session and releases the daemon's hold. An unknown UID, a UID
matching both sessions or an unattached caller is `PERMISSION_DENIED`. The daemon closes the held
descriptor on withdrawal or shutdown. It keeps the companion generic allowlist unchanged, and no
companion generic method carries a descriptor. The App's `DaemonClient` wraps the three methods: an
offer takes the token and descriptor and does not close the caller's descriptor, and the caller
closes the duplicate returned by take. `DaemonCompanionTunChannel` implements
`CompanionTunChannel`: `offer` sends the token with the descriptor, `take` returns a
`CompanionTunLease` with the descriptor and token, and `withdraw` releases the hold. The Companion
forwarder establishes a new UUID token with each main-user TUN and offers the same token every 5 s;
the Managed Primary's core service takes the lease before start and every 2 s while running, and
sets `CoreOverrides.forwardTunFd` for the second inbound. The offer, withdrawal and second-inbound
lifecycle is described in [VPN](#vpn).

The owner lookup uses the same typed pattern outside the generic dispatcher and exclusive gate.
The primary session's `resolveCompanionOwner(protocol, sourceIp, sourcePort, targetIp, targetPort)`
is synchronous and returns the package or null. It accepts only the primary session and requires a
companion session; a denial, a missing companion session or a missing result returns null. The
daemon's `CompanionOwnerLookup` opens the main-user (user 0) App `BridgeProvider` and calls
`resolveOwner` under uid 1000; the provider's `owner` reply is the package, and a missing or empty
reply is no result. The Companion App provider resolves with a main-user `ConnectionOwners`
three-argument lookup, creating that resolver lazily once and keeping it resident for the process;
its close follows the provider lifecycle. Each lookup is a synchronous provider open and call on
the daemon thread, not a table snapshot. On the Managed Primary, the public `ConnectionOwners`
routes `companion-tun` to the App-installed `CompanionOwnerBridge` (`DaemonCompanionOwnerBridge`),
which calls this typed daemon method through `DaemonClient` on a dedicated thread with a 5 s
timeout. A failure or timeout returns null, and after a timeout that App process answers later
owner lookups with null without waiting. `DEFAULT-TUN`, a null name and any other name stay on the
three-argument local resolution in the Managed process.

## Instance lock and lifecycle

The single-instance lock is the abstract socket `app.tekit.daemon`
([`DaemonLock`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt)). A connection with no
byte is a probe; `0x41` asks the daemon to attach to the App; `0x59` asks it to yield; `0x56`
is answered with the holder's version code as a big-endian int; `0x55` is answered with the holder's
target user id as a big-endian int. Only uid 1000 may ask for a yield, and only uid 1000 or the primary
session's App uid may send the other requests. The App only
probes: a refused connect tells it that no daemon exists. `DaemonLock.acquire`
distinguishes "another instance holds it" (probe answers) from a real bind failure, which the
runtime treats as fatal.

[`Lifecycle`](../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt) owns the only
`DaemonState` transition: `STARTING -> SERVING <-> EXCLUSIVE(op) -> STOPPING`. A mutating method
takes the instance for up to 5 s and is refused with `UNAVAILABLE` while another exclusive runs or
the instance is starting/stopping. `system.stop` records the current boot count for Companion
automatic-activation suppression, then moves to `STOPPING` immediately and exits after a
500 ms reply grace; a successful teardown schedules its self-uninstall 1 s after the reply, and the
daemon shuts down after the uninstall completes; a failed `system.restart` keeps the old instance
serving. Exit hooks are bounded at 10 s
each and are the only cleanup point (both App bridges, Ensure, display trial, both display
wrappers).

### Instance handoff

`update.install` and `system.restart` replace the daemon with a process started from the installed
APK; the manual activation command is not involved. Both keep the daemon's current target. The
running instance keeps the lock and keeps serving while the new `app_process` starts, because the
first start from a freshly installed APK can take many seconds. Steps
([`Handoff`](../daemon/src/main/kotlin/app/tekit/daemon/Handoff.kt)):

1. The running instance spawns `DaemonMain daemon <userId>`, with the replacement target as the last
   argument, and waits up to 120 s. Calls that arrive meanwhile share the outcome.
2. The new process finds the lock held, builds its runtime and pushes its binder into the App of its
   target user, for up to 30 s. The App holds both daemons from here on, so it is never disconnected
   during the handoff. Calls to the new daemon wait until it has published its primary session; its
   companion bridge starts only after that.
3. An App process of the target user that outlived the package replacement runs the replaced APK.
   The attach reply shows it (`processSourceDir` is absent or differs from `sourceDir`, or the App
   refuses the attach), and the new process ends it once with `killApplicationProcess`; the next
   attach starts the App from the installed APK. The system then restarts the App's services and
   reconnects its accessibility service. A persistent App process is left running until step 6,
   because the system would restart it from the replaced APK and the running instance may keep
   tekit in the persistent-app list.
4. The new process sends the yield request once and retries the bind for up to 35 s.
5. The yield request ends the wait: the running instance sends its reply, runs its exit hooks and
   exits, which frees the lock.
6. The new process binds the lock and starts serving. For a persistent App process that runs the
   replaced APK it removes tekit from the persistent-app list and drops the process record with
   `killUid`; the App may crash on start before the system gives that record up and starts it from
   the installed APK. If the list cannot be changed the process is left alone and the failure asks
   for a device restart. The new process then attaches to the App to publish its primary session,
   and a non-main target starts its companion bridge after that.

If the new process dies or never asks, the running instance stays in charge and reports the failure.

A `boot` start that finds the lock held takes over when the holder targets another user, does not
answer the target query, is older than its own build or reports no version; otherwise it asks the
holder to attach to the App again and exits. A `daemon` start always takes the instance over;
`update.install` and `system.restart` use it.

The App's handshake compares `system.hello`'s `daemonVersionCode` with its own build and reports
either direction as a version mismatch without starting a restart. When two daemons are attached to
the same App during a handoff, `DaemonRegistry` uses the latest one and falls back to the survivor
when that one exits.

## App state and daemon statelessness

`app-state.json` version 2 is the App-owned product state record
([`AppState`](../app/src/main/kotlin/app/tekit/state/AppState.kt),
[`AppStateCodec`](../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt),
[`AppStateStore`](../app/src/main/kotlin/app/tekit/state/AppStateStore.kt)). It lives in
device-protected `files/app-state.json`, because the daemon and the VPN must work before the first
unlock. Only the main App process writes it: `TekitApplication` returns early for any other process
name, otherwise constructs one `ProductRuntime` with one store. Writes are `tmp -> fsync -> atomic
rename` under a store lock; the runtime publishes an immutable `Snapshot` after each write.

The schema is in [contracts.md](contracts.md#state-file-app-statejson-version-2); the upgrade map
is in the codec.
The App also owns the log buffer at shared `/sdcard/tekit/logbuffer` and the mihomo home in
device-protected `files/mihomo/`. The density trial is persisted in `display`; the daemon keeps the
live ten-second timer. No start or attach path settles a surviving trial, and the handshake reads
no display state.

The daemon persists no file of its own. It keeps only in-memory state: the target user, the primary
[`AppSession`](../daemon/src/main/kotlin/app/tekit/daemon/AppSession.kt) and, for a non-main target,
the main-user companion session, each with the App's APK identity, its user and the five service
binders from the bridge reply, the `selfRegistered` and
`cgroupDetached` flags, the target and main `DisplayDensity` wrappers with their recorded baselines,
the `lastError` and the restart schedule in
[`DaemonRuntime`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt); the last
`DevicePolicy` in the selected Ensure engine; the display trial timer in `DisplayDensity`; the one
held companion TUN descriptor; and open log streams.
A daemon restart loses all of it; the App re-attaches. A Primary handshake pushes policy and reads
permissions; the main Companion handshake reads only `system.hello` and `system.status`.
Policy and permission state reach the daemon through the Primary handshake and explicit UI actions;
App-persisted display state reaches it only through explicit display actions, and the startup
display baseline for a main target is measured at attach.
Managed-profile facts are system state: every profile call reads them from the system user,
device-policy and package services; the daemon keeps no profile record.

The runtime role is separate from `app-state.json`: it is derived at process start and is not
persisted, as described in [App runtime role](#app-runtime-role).

## App runtime role

[`RoleResolver`](../app/src/main/kotlin/app/tekit/RuntimeRole.kt) resolves one `RuntimeRole` at App
process start from the process's Android user
(`Process.myUid() / Endpoints.USER_ID_RANGE`) and the size of the public
`UserManager.getUserProfiles()` list; a failed profile-list query supplies `null`. The role is not
stored as product state.

| Process user | Profile list | Role |
| --- | --- | --- |
| main (user 0) | any | `COMPANION` |
| non-main | exactly one (`1`) | `UNSUPPORTED` |
| non-main | any other size, or query failed | `PRIMARY` |

The roles gate startup and UI and select the process-level VPN mode: `VpnProcessMode.forwarder` is
true only for `COMPANION`; `PRIMARY` and `UNSUPPORTED` run the core mode. The runtime handshake
follows the role:

- [`TekitApplication`](../app/src/main/kotlin/app/tekit/TekitApplication.kt) resolves the role,
  constructs the single `ProductRuntime` with that role and starts `StartupCoordinator`. It does not
  start [`DockController`](../app/src/main/kotlin/app/tekit/dock/DockController.kt).
- [`StartupCoordinator`](../app/src/main/kotlin/app/tekit/StartupCoordinator.kt) arms role-specific
  tracks after unlock. `PRIMARY` runs the core VPN watch with its own `vpnWanted`,
  `consentIntent` from `VpnService.prepare`, profile validation, backoff and `VpnController.start`.
  `COMPANION` keeps the daemon activation listener and [`ActivationController`](../app/src/main/kotlin/app/tekit/ActivationController.kt),
  and runs the forwarder follow watch: it reads the main user's
  `Settings.Secure.always_on_vpn_app`, starts the forwarder when the selection is `app.tekit`,
  `consentIntent` is empty and the service is not `Running` or `Starting`, and stops a live
  forwarder when the selection names another package or is empty. `UNSUPPORTED` starts no
  background track.
- [`MainActivity`](../app/src/main/kotlin/app/tekit/MainActivity.kt) opens `SettingsActivity` only
  for `PRIMARY` and finishes for `COMPANION` and `UNSUPPORTED`.
  [`SettingsActivity`](../app/src/main/kotlin/app/tekit/SettingsActivity.kt) finishes unless its
  role is `PRIMARY`; [`DockActivity`](../app/src/main/kotlin/app/tekit/DockActivity.kt) finishes
  without showing a dock. The Companion hosts no page. When the daemon targets another user, the
  main Companion attaches as the companion session, whose generic RPC allowlist is `system.hello`
  and `system.status`; the typed companion TUN methods are its explicit descriptor exception, and
  the typed `resolveCompanionOwner` lookup is allowed only to the primary session and requires that
  companion session.
- The `ProductRuntime` handshake reads `system.hello` and `system.status` and publishes the local
  connection, build relation and status. For the `PRIMARY` role it also runs two calls under
  `vpnPolicyLock`: first `system.policy` with
  `snapshot.state.config.toDevicePolicy(vpnEnabled = snapshot.state.vpnWanted)`, then
  `system.permissions`. With a managed target that permission snapshot is the main user's four
  gates. An `UNKNOWN_METHOD` reply is tolerated; a daemon disconnect or an attachment that is no
  longer current aborts the handshake. Explicit UI policy pushes keep their own error handling.
  The `COMPANION` role's handshake uses only `system.hello` and `system.status`; it sends no policy
  and reads no permissions, and the main-user companion session's generic allowlist is those two
  methods. The Primary's VPN controls `startVpn`, `disableVpn` and `observeVpnStops` act only in
  the `PRIMARY` role; the Companion has the forwarder follow watch instead. No handshake sends
  `mdm.reconcile`, settles a display trial, removes an engineering-mode task or sends
  `system.restart`.
- The Companion automatic activation runs through
  [`ActivationController`](../app/src/main/kotlin/app/tekit/ActivationController.kt),
  [`EngineerModeActivationService`](../app/src/main/kotlin/app/tekit/EngineerModeActivationService.kt)
  and the marker and suppression reads of
  [`CompanionTarget`](../app/src/main/kotlin/app/tekit/CompanionTarget.kt) and
  [`CompanionSuppression`](../app/src/main/kotlin/app/tekit/CompanionSuppression.kt). The
  Status page's manual activation entry remains on the Primary: it copies the direct command and
  opens the engineering-mode page for the user to run it; it does not use the accessibility
  automation. The automatic conditions, target and success signal are in
  [Startup and daemon activation](#startup-and-daemon-activation).

## Managed profile

The first bootstrap provisions the managed profile with the one-shot uid 1000
[`ProfileSetupMain`](../daemon/src/main/kotlin/app/tekit/daemon/ProfileSetupMain.kt), launched from
the installed main-user APK. The helper decides from the device-global
`Settings.Global.tekit_managed_profile_user` marker and the main user's managed children. With no
marker and no managed child it creates `tekit` (parent user 0, managed flag, disallowed packages
from the system-package list), immediately writes the marker and waits up to 60 s for the profile
to be running, unlocked and initialized. An existing managed child without a marker is
`existing_without_marker` and is not adopted; a present marker must parse to the sole managed child,
enabled and not quiet, which is then adopted. The helper never sets or queries a profile owner,
never enables or un-quiets a profile and never replaces a marker; a failure leaves the marker and
profile in place. The rules are in [contracts.md](contracts.md#bootstrap-profile-helper).

The daemon serves the main user's managed profile through `profile.status`, `profile.ensure` and
`profile.installSelf`
([`ProfileHandlers`](../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileHandlers.kt)).
Only an instance whose target is the main user serves them; any other target is `BAD_REQUEST`. The
daemon started by the first bootstrap targets the managed user and therefore refuses these methods.
They need the attached App session and return `UNAVAILABLE` without it; `profile.installSelf`
requires that session's package to be `app.tekit` (`PERMISSION_DENIED` otherwise). `profile.status`
is read-only; `profile.ensure` and `profile.installSelf` take the exclusive gate. The DTO fields
and request bounds are in [contracts.md](contracts.md#managed-profile).

The profile API reads the main user's profile group through the daemon's system `UserManager`.
Profiles are the users other than user 0 that carry `FLAG_MANAGED_PROFILE`. The status describes the
managed child with the lowest user id; a second managed child is a `multiple` conflict that blocks
ensure. `enabled` is `FLAG_DISABLED` clear, `quietMode` is `FLAG_QUIET_MODE` set, and `initialized` is
`FLAG_INITIALIZED` set.

The profile owner is queried in two steps. The daemon first checks the `device_policy` service and
reflects `DevicePolicyManager.getProfileOwnerAsUser(int)` on its own context; no service, a failed
reflection or a failed call leaves the answer unknown. It then asks the attached App through bridge
method `profileOwner` for that user id; the App checks the same service and reflects the method with
its own `DevicePolicyManager`. A successful query with no owner is `ownerKnown=true`, `owner=null`; a
failed query is `ownerKnown=false`. The daemon reports an unknown owner as the `owner_unknown`
conflict and never treats it as "no owner".

`profile.status` returns parent user 0 and, for the selected managed child, the owner fact, flags,
running/unlocked state, and whether `app.tekit` is installed in that user with its version and
sourceDir. A missing profile reports `managed=false`, `ownerKnown=true` with owner null, and no
package facts. `conflict` is null or one of `multiple`, `owner_unknown`, `owner_present`, `disabled`
and `quiet`. `canCreate` is the App-supplied package service's `FEATURE_MANAGED_USERS` check and
`UserManager.canAddMoreManagedProfiles(0, false)`; a failed capability query reports false and an
existing managed profile reports false. It is informational: `profile.ensure` asks the system to
create a profile whenever none exists, and a false `canCreate` does not replace the system's answer.

`profile.ensure` creates a managed profile with
`UserManager.createProfileForUserEvenWhenDisallowed(name, FLAG_MANAGED_PROFILE, 0, disallowedPackages)`
when none exists. It sets no profile owner and does not use the device-policy service. A null
creation result or a created id that is not a positive child user id is `INTERNAL`. The disallowed
list is built from the main user's packages queried with `MATCH_ANY_USER|MATCH_UNINSTALLED_PACKAGES`:
every package with `ApplicationInfo.FLAG_SYSTEM`, minus the 14-package retained set below, sorted
and deduplicated. An updated system app carries `FLAG_SYSTEM` alongside `FLAG_UPDATED_SYSTEM_APP`
and is treated as a system package.

```text
android
android.auto_generated_rro__
android.ext.shared
android.ext.services
com.android.providers.settings
com.android.packageinstaller
com.android.webview
com.android.providers.media
com.android.documentsui
com.android.externalstorage
com.android.providers.downloads
com.android.settings
com.android.keychain
com.sprd.engineermode
```

An existing managed child is adopted only when the owner is known, the owner is null, the profile is
enabled and it is not quiet; otherwise ensure returns `created=false` with the conflict status and
changes nothing. It never enables, un-quiets or sets an owner on an existing profile, never recreates
a profile and never installs a package. Adoption and a newly created profile both wait for the
profile user to be running, unlocked and initialized. The daemon starts a profile with
`IActivityManager.startUserInBackground` and never brings it to the foreground; a new profile is
started immediately, an adopted one only when it is not ready. A user that the system does not start
and does not report running is `INTERNAL`; a wait that expires is `TIMEOUT`. A readable
`initialized=false` keeps waiting; an initialized flag that cannot be read because the profile list
query failed does not block a running, unlocked profile.

`profile.installSelf` requires the attached session to be `app.tekit` (`PERMISSION_DENIED` otherwise);
the daemon already requires the main target. The target user must be an enabled, non-quiet managed
child of user 0, with a known absent owner; otherwise the call is `BAD_REQUEST`. It reads the
installed `app.tekit` in that user with `GET_SIGNATURES|GET_SIGNING_CERTIFICATES` and compares the
signer MD5 with the session's signature; a certificate that differs or cannot be read is
`BAD_REQUEST`. An installed version equal to the session version returns the installed facts without
installing; a higher installed version is refused; only an absent or older package is installed.

Before installing, the daemon waits for the profile to be ready, starting it in the background when
needed, and refuses with `BAD_REQUEST` when the installed `app.tekit` in the profile or in user 0 has
split APKs. It writes `app.tekit` to the global `install_whitelist`, opens `session.sourceDir`
read-only, and installs the base APK through the App-supplied `IPackageInstaller` for the profile
user, with installer package `com.android.packageinstaller`, the session's size and MD5, and the
session's version.
It confirms that PackageManager reports at least the target version, then reads back the profile
user's installed version and sourceDir for the reply. The call writes no MDM row, sends no OEM
refresh and does not change the MDM scope; it leaves the main-user package untouched and does not
change the daemon target.

There is no profile activation or target-switch method: a daemon's target user is set only when
the process starts. The App has [`DaemonClient`](../app/src/main/kotlin/app/tekit/DaemonClient.kt)
helpers `profileStatus`, `profileEnsure` and `profileInstallSelf`; the ensure and install helpers
extend their RPC deadlines to cover the daemon-side waits. No App screen or flow calls them. The
first bootstrap does not use these methods: its uid 1000 profile helper and shell sessions provision
the profile and both App installs. A profile-target App resolves its own runtime role and uses the
same handshake as every App process.

## Display density

The Primary UI's `Device` page density control calls `display.baseline`, `display.try`,
`display.confirm` and `display.cancel` through the primary session. The App persists `display.baseDensity`,
`display.targetDensity` and the open trial: it writes the trial before `display.try` and clears it
on confirm or cancel. No start or attach path settles a surviving trial, and the handshake reads no
display state. The daemon owns the live ten-second timer and the exit-hook rollback; the
App-persisted trial is the recovery evidence when the daemon was killed.

`DisplayHandlers` serves the four display methods from the primary session on every daemon target
and keeps the attached-App check. The daemon target selects the display: a main target addresses
the target display, and any other target addresses the main display.
[`DaemonRuntime`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt) holds a target display
(`DisplayDensity`, `userId = target`) and a main display (`DisplayDensity`, `userId = 0`), both
using the primary session's `windowManager` binder; shutdown and exit close both. `display.baseline`
returns a recorded baseline for the selected display; when
none is recorded and `measure=true`, it measures the selected display and records the baseline;
when none is recorded and `measure=false`, it returns `NOT_FOUND`. A daemon targeting a user other
than main does not touch or record the target display's baseline. `BootCoordinator` measures the
startup baseline only for a main target; a managed target obtains the main-display baseline
through `display.baseline` with `measure=true`.

Real-device `setForcedDisplayDensityForUser` and `clearForcedDisplayDensityForUser` on the main user
through the managed Primary's App-supplied `windowManager` binder are not verified: OEM permission
and SELinux behavior, rollback and closing both display wrappers are not covered by JVM tests.

## Startup and daemon activation

`TekitApplication.onCreate` resolves the runtime role and constructs `ProductRuntime(role)`. The
runtime loads the state off the main thread, adopts the persisted VPN intent, registers the daemon
listener, settles an interrupted update and opens log storage after the first unlock. The
[`BootReceiver`](../app/src/main/kotlin/app/tekit/BootReceiver.kt) starts the process after
`BOOT_COMPLETED` and re-arms the idempotent startup coordinator; `UnlockState` gates the startup
tracks on the first `ACTION_USER_UNLOCKED`.

[`StartupCoordinator`](../app/src/main/kotlin/app/tekit/StartupCoordinator.kt) arms the role-specific
tracks. `PRIMARY` runs the core VPN watch after unlock: it uses the Primary's `vpnWanted`,
`consentIntent`, profile validation, backoff after a failed start and `VpnController.start`. Only
the Network page's master switch clears `vpnWanted`; a system or
another-app revocation is reported, and the watch keeps retrying while the ensurer maintains the VPN
gates. `COMPANION` keeps the daemon activation listener and `ActivationController` and runs the
forwarder follow watch over the main user's always-on VPN selection: it starts the forwarder when
the selection is `app.tekit`, `consentIntent` is empty and the service is not `Running` or
`Starting`, and stops a live forwarder when the selection names another package or is empty. The
Companion has no local VPN switch and does not read its local profile or `vpnWanted` for VPN
control. `UNSUPPORTED` starts no background track.

The Managed Primary is the VPN source of truth. Its `vpnWanted` and policy push drive the daemon's
main-user Ensure engine, including `Settings.Secure.always_on_vpn_app` for `app.tekit`; the
Companion forwarder follow watch starts a forwarder on that selection and stops it when the
selection clears. Turning the Primary's switch off pushes `system.policy(vpnEnabled=false)`, runs
`vpn.restore` and stops the core; the main-user always-on selection is cleared, so a live Companion
forwarder stops. Merged dual-end VPN status and UI state are not implemented.

On the Primary, the Status page's activation section shows
the direct command and an engineering-mode button; the button copies the same direct command to the
clipboard and opens `com.sprd.engineermode/.EngineerModeActivity`. The user pastes and runs the
command in the Adb shell page. The command is one line, and `<userId>` is the App's current user:

```text
/system/bin/env CLASSPATH=<sourceDir> /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <userId>
```

The engineering-mode page is only a launcher, not a result channel. A missing APK path or an
unconstructable command is reported and the page stays closed. The Status page is part of the
Primary UI; the Companion and Unsupported roles have no UI.

The Companion automatic activation uses the accessibility service and starts the same direct command
for the marked managed-profile user.
[`ActivationController`](../app/src/main/kotlin/app/tekit/ActivationController.kt)
evaluates it when the Companion process starts after unlock, when the accessibility service
connects, on `ACTION_USER_PRESENT` and when the daemon dies;
[`StartupCoordinator`](../app/src/main/kotlin/app/tekit/StartupCoordinator.kt) arms the daemon
death listener and the post-unlock check, and
[`EngineerModeActivationService`](../app/src/main/kotlin/app/tekit/EngineerModeActivationService.kt)
triggers it on connect and on the broadcast. It requires the `COMPANION` role,
`AppConfig.autoActivation` enabled in the Companion's own app-state, the accessibility service
connected, an unlocked screen, no daemon attached and no running daemon, no attempt mark in the
current boot/package period, a target and no suppression for the current boot. The target is the
decimal user id in `Settings.Global.tekit_managed_profile_user`
(`Endpoints.MANAGED_PROFILE_USER_KEY`), accepted only as an integer in 1..`MAX_USER_ID`; a missing,
malformed or unreadable marker leaves no target and never falls back to user 0. There is no other
automatic target source. The command's `sourceDir` is the Companion's own installed APK and its
target is the marker user. The success signal is the daemon's companion-session attach, which
appears only after the Primary session is published. Every automatic activation attempt and a
deliberate stop record an [`ActivationAttempts`](../app/src/main/kotlin/app/tekit/ActivationAttempts.kt)
mark for the boot/package period, so a failed or stopped daemon is not automatically retried in that
period. Without a Companion or its accessibility service, the Primary manual EngineerMode command
remains the path.

The daemon's `system.stop` handler writes the current `Settings.Global.BOOT_COUNT` string to
`Settings.Global` key `tekit_auto_activation_suppressed_boot`
(`Endpoints.AUTO_ACTIVATION_SUPPRESSION_KEY`) before it shuts down. A missing boot count or a failed
read or write is logged and the stop proceeds. `system.restart` and teardown do not write the
suppression. The Companion compares the current `BOOT_COUNT` with that marker: equal values suppress
automatic activation for that boot; a missing, malformed or different marker, or a failed read, does
not suppress. A Primary deliberate stop is therefore not followed by an automatic restart in the
same boot; a later boot resumes automatic activation. The manual direct command remains available.

On a first install, the bootstrap starts `SettingsActivity` in the managed profile with
`Endpoints.EXTRA_INSTALLER_APP_CONFIG`, the Base64 payload passed with `am start`. The managed
process is the `PRIMARY`; `SettingsActivity.onCreate` reads the extra and calls
`ProductRuntime.applyInstallerConfig`. The config is decoded strictly as `AppConfig` and applied
only when `app-state.json` did not exist when the process started, at most once per process; an
existing record is never overwritten and a bad payload is logged and ignored. The main Companion is
not started and receives no extra. The Companion automatic activation reads `autoActivation` from the
Companion's own `app-state.json`; the installer appConfig configures only the managed Primary. The
installer and helper never decode the payload. The App has no in-app first-run bootstrap or onboarding
flow.

## Install, uninstall, self update, teardown

### Managed package install

[`InstallActivity`](../app/src/main/kotlin/app/tekit/InstallActivity.kt) opens every managed install:
the App's file picker starts it, and other apps reach it through its `VIEW` filters. It is exported,
so it only inspects the file; the install starts when the user confirms. A failed install keeps the
opened source and can be repeated from the same card.

[`InstallPackages`](../app/src/main/kotlin/app/tekit/InstallPackage.kt) reads the file where it is
and writes no copy: a `file:` URI by its path, any other URI through the descriptor the provider
returns, opened by its `/proc/self/fd` path. A source that can only be read in order (a pipe, or a
descriptor that cannot seek) is refused with a request to save the file to local storage first. The
format is recognised from the content: a zip with `AndroidManifest.xml`
at its root is an APK, a zip with APK entries is a bundle (APKS from SAI or bundletool, APKM, XAPK).
An encrypted APKM is not a zip and is refused. A split is identified by the `package` and `split`
attributes of its binary manifest ([`ApkManifest`](../app/src/main/kotlin/app/tekit/ApkManifest.kt)),
not by its file name. A bundle without a supported ABI, with several bases or with several packages
is refused.

[`SplitSelection`](../app/src/main/kotlin/app/tekit/SplitSelection.kt) sorts the splits into features,
ABIs, densities, languages and others, and builds the `SplitPlan` the user can change. Its defaults
are:

- every feature and every split of an unknown kind;
- one ABI for the whole bundle: the first of `Build.SUPPORTED_ABIS` that the base and all features
  with ABI splits offer, else the first one offered at all;
- one density per base or feature: the lowest not below the panel's, else the highest;
- the languages of the system locales and those whose splits the installed version has.

Dropping a feature drops its configuration splits, choosing it adds their defaults, and choosing one
of its configuration splits adds the feature. A selection that leaves the base or a selected feature
without a usable ABI or without a density, although the bundle offers such splits, shows a warning
but can be installed. The source stays open until the install succeeds or the card closes.

A plain APK is read with the App's `PackageManager`. A bundle's APKs are read from the archive by
[`ApkStream`](../app/src/main/kotlin/app/tekit/ApkStream.kt) in one pass over each entry: the binary
manifest, the signer (v3, else v2 from the APK Signing Block, else the v1 PKCS#7 certificate), the
md5 and the size. The base must not be `app.tekit`; it must have a positive version and a signing
certificate. A bundle's label and icon come from its metadata (`manifest.json`, `info.json`,
`meta.sai_v2.json` or `meta.sai_v1.json`, and `icon.png`), else from the installed version, else
the package name and the default icon.

[`ManagedApps.install`](../app/src/main/kotlin/app/tekit/ManagedApps.kt) builds an `MdmRow` from the
base APK (`appId=0`, label as name, empty download URL, type 0, rating 0). Before the call it persists
the package into `mdmScope`, writes an `InstallClaim` and adds the package to `PendingInstalls`; the
VPN snapshot is refreshed so the rewriter hides it.

`mdm.rowWrite` carries the `MdmRow`; `mdm.install` carries 1–64 read descriptors and only the target
package name, version, the md5 and size of each descriptor and the timeout, never the row itself.
[`DaemonStreams`](../app/src/main/kotlin/app/tekit/DaemonStreams.kt) feeds every APK through a
reliable pipe from its source; a source failure closes the pipe with an error. The daemon writes
each descriptor into the session while computing its md5 and abandons the session when the md5 or
the size differs or the writer reported an error. The App writes the row first. The
daemon then checks that the row exists with the requested version, adds the package to the install
whitelist, requests the OEM refresh and waits 2 s, then runs one PackageInstaller session in the
main user owned by uid 1000 with installer `com.android.packageinstaller`: `base.apk`, `splitN.apk`, `fsync`, commit,
wait for the local `IIntentSender` result, and confirm that PackageManager reports at least the
target version. It returns the version PackageManager actually reports; when that differs from the
requested row, the App writes the corrected row with `mdm.rowWrite`. The App's RPC deadline is the
daemon timeout (300 s default) plus 30 s.

On success the App adds the package to `managedApps` and drops the claim and pending entry, then
writes the bundle's `.obb` entries to `Android/obb/<package>`; a failed write is reported but leaves
the package installed and managed. A definite failure drops the claim but keeps `mdmScope`; a failure
whose request may have executed keeps the claim for reconcile. A failed row write happens before the
install, so its claim is dropped.

`mdm.uninstall` removes only the main-user package; `mdm.rowDelete` deletes the catalogue row and
refreshes mdmservice. [`ManagedApps.uninstall`](../app/src/main/kotlin/app/tekit/ManagedApps.kt) calls them in
that order and clears `managedApps`, `mdmScope` and `installClaims` only after both succeed. An
already absent package is success. `app.tekit` is rejected by both: self removal belongs to self
update and teardown.

### System-app store

The `系统应用` tab reads the catalogue with `mdm.apps`: the daemon folds `APP_INFO` to one row per
package, pairs each row with the installed version PackageManager reports for the main user and
skips `app.tekit`.
[`SystemApps`](../app/src/main/kotlin/app/tekit/SystemApps.kt) drops packages in `managedApps` or
`mdmScope`, so the tab and `我的应用` are disjoint.

A system-app install writes the row with `mdm.rowWrite`, then downloads `DOWNLOAD_URL` through
[`ApiClient`](../app/src/main/kotlin/app/tekit/ApiClient.kt) straight into the `mdm.install` pipe.
`ApkStream` reads the body as it passes: a size or md5 that differs from the row, or an APK whose
package, version or signer differs, fails the writer, so the daemon abandons the session. It does
not write `managedApps`, `mdmScope`, `installClaims`, `alwaysRunApps` or `PendingInstalls`, so the
package stays out of tekit's management and hidden-app sets. A system-app uninstall calls only
`mdm.uninstall`; the catalogue row stays, the list then shows the app as not installed and it can be
installed again. Catalogue rows are the store, not installation records.

### Self update

Self update accepts only the composite release package.
[`UpdatePackage`](../app/src/main/kotlin/app/tekit/UpdatePackage.kt) accepts the whole
`tekit-<versionName>-<versionCode>.tar.zst` or its volumes (`*.tar.zst.00`, `.01`, ...). The first
selection must be the whole archive or `.00`; when the zstd stream crosses a volume boundary the
App asks the user to pick volume 2, 3, ... and reads only that file. The picked files are
concatenated through `VolumeInputStream`, the zstd frames are decoded, and only
`tekit/update/tekit.apk` is read from the tar, as a stream; `boot/`, `cert/`, `README.txt`,
`SHA256SUMS` and directories are ignored, unsafe entry paths are rejected, and the APK is capped at
512 MiB. No file is written.

[`SelfUpdate`](../app/src/main/kotlin/app/tekit/SelfUpdate.kt) reads the package twice. The first
pass reads the APK's manifest, signer, md5 and size with `ApkStream`; it accepts only `app.tekit`
and requires a version not lower than the installed one and the same signing certificate. It then
persists `update = INSTALLING`; the second pass reads the same picked files again, without asking
for volumes, and streams the APK through a pipe with `update.install` (600 s daemon timeout). The
daemon installs only bytes with the first pass's md5 and size. `update.install` requires the main
target; a daemon targeting another user refuses it with `PERMISSION_DENIED`. The daemon refuses the
update while the App process is persistent and asks for a device restart. It writes the target self
row first, keeps the whitelist, installs, confirms the version and rewrites the row to the installed
version. It schedules a restart from the installed `sourceDir` for the target user; the reply leaves
before the restart. On a failed install it re-asserts the old row if the old App session is still
attached.

The App settles `INSTALLING` only from the installed version. It stays open for a grace period of
660 s; then a version below the target becomes `FAILED`, but a later observed success turns
`FAILED` back to `COMPLETE`.

### Teardown

`teardown` requires the main target; a daemon targeting another user returns `PERMISSION_DENIED`
before the steps. It runs under the exclusive gate and executes, in order:

1. `uninstall_apps`: uninstall `managedApps`; an absent package counts as success.
2. `mdm_rows`: delete catalogue rows of `managedApps + mdmPackages`.
3. `mdm_policy`: remove tekit's USB/Bluetooth helper rows and the managed whitelist entries, then
   refresh the catalogue.
4. `system`: remove tekit's accessibility component, clear always-on VPN/lockdown only when still
   tekit's, remove the VPN icon, clear tekit's assistant, restore DocumentsUI and the VPN confirm
   dialog, remove tekit, the engineering mode and the always-run entries from the persistent-app list, restore the VPN AppOps, and
   cancel an open density trial.
5. `uninstall_self`: when this step is selected and every executed step succeeded, remove tekit's
   row and whitelist, then schedule the self-uninstall 1 s after the reply.

A failure keeps tekit installed, re-asserts its self row and whitelist, restarts Ensure and returns
the per-step failures.

Without a daemon, the App still opens the same plan: the daemon steps are shown greyed with `Daemon
未连接`, and the available path asks the system uninstaller for each managed package, then for
`app.tekit` itself. This partial uninstall cannot restore system settings or MDM state, and the plan
says so.

## Ensure

Each daemon Ensure engine is built from a
[`PolicyScope`](../daemon/src/main/kotlin/app/tekit/daemon/ensure/PolicyScope.kt) of settings,
packages, `appUid`, appOps and helperPolicy. For a main target the target-user engine uses
`runtime.settings`, `runtime.packages`, the primary session's App UID, the daemon's AppOps and
helper policy, and `includeAssistant = true`; its loop starts at primary attach with the default
policy. For another target the daemon creates `mainEnsureEngine` on primary attach: a main-user
`SettingsStore(providers, 0)` and `mainPackages`, the companion session's App UID when present or
`mainPackages.getPackageUid(app.tekit)` otherwise (a `NOT_FOUND` lookup leaves it null), the shared
AppOps and helper policy, and `includeAssistant = false`. Its loop starts on the first
`system.policy`, and that policy is applied before the loop starts, so the default policy does not
write the main user's settings. The main user has no dock UI, so the Assistant ensurer is excluded
from `mainEnsureEngine`; the other ensurers run, including Bluetooth, USB debugging, accessibility,
VPN, DocumentsUI and persistent apps.

[`EnsureEngine`](../daemon/src/main/kotlin/app/tekit/daemon/ensure/EnsureEngine.kt) runs one pass
over its ensurers under one lock, immediately on `system.policy`/`system.repair` and every 10 s
while its loop runs. `system.policy`, `system.permissions` and `system.repair` are served by the
engine selected from the daemon target; a missing engine is `UNAVAILABLE`. `system.permissions`
reads the snapshot and does not start the loop. Before the first `system.policy`, a pass uses the
default policy (`usbDebugging=false`, `allowDocumentsUi=false`, `allowBluetooth=false`,
`vpnEnabled=false`, `alwaysRunApps=[]`); a `system.repair` call before the first `system.policy`
runs a pass with that default and does not start the loop. The target-user engine for a main target
starts its loop at primary attach; the main-user engine for another target starts its loop on the
first `system.policy`. The managed Primary's handshake pushes a policy and reads the permission
snapshot, while the main Companion handshake pushes none. The settings Ensure writes are outputs,
not the source of the policy.
Each ensurer owns one setting and never touches another ensurer's key:

| Ensurer | Write |
| --- | --- |
| Accessibility | add tekit's component, `accessibility_enabled=1` |
| VpnAppOp | while `vpnEnabled`: App `activate_vpn=ALLOWED`, mdmservice `=IGNORED` |
| AlwaysOnVpn | while `vpnEnabled`: `always_on_vpn_app=app.tekit`, `always_on_vpn_lockdown=1` |
| VpnIcon | add `vpn` to `icon_blacklist` (default `rotate,headset`) |
| Assistant | `assistant=app.tekit/app.tekit.DockActivity` |
| UsbDebugging | helper row `{3:1,19:1}` and `adb_enabled` read-back |
| Bluetooth | helper row `{2:1}` |
| DocumentsUI | enable/restore `com.android.documentsui` |
| VpnConsent | while `vpnEnabled`: disable `com.android.vpndialogs/.ConfirmDialog` |
| PersistentApps | add `alwaysRunApps` and `com.sprd.engineermode`; remove tekit and the entries this instance added |

The one-shot cleanup is the separate `vpn.restore` op, not an ensure pass. It clears the main
user's tekit always-on/lockdown when it names `app.tekit`, restores the main App and
mdmservice `activate_vpn` ops, and restores the VPN confirmation dialog through
[`VpnRestore`](../daemon/src/main/kotlin/app/tekit/daemon/system/VpnRestore.kt). The primary session
may call it on a managed target, where it acts on the main user; it uses `mainSettings`,
`mainPackages` and the main App UID. The ten-second loop never runs it; `system.permissions` stays
the four gates.

## MDM catalogue and application list

The catalogue is the OEM `APP_INFO` table behind `AppInfoProvider`
([`MdmCatalog`](../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt)). Provider access and
main-user installs use user 0 regardless of the daemon target. Writes use the
provider's camelCase keys, reads/selects use uppercase columns; a row is updated in place and
inserted only when absent. `insert`'s URI is ignored. Every write is one provider call; a batch is
not a transaction. `mdm.rowWrite` only upserts; `mdm.rowDelete` refreshes when it removed rows, and
`mdm.install`, `update.install`, `mdm.appListApply`, self registration and teardown send
the OEM refresh broadcast and wait 2 s; the provider remains authoritative.

tekit's own row is asserted by
[`SelfRegistration`](../daemon/src/main/kotlin/app/tekit/daemon/mdm/SelfRegistration.kt) with
`appId=1922656`, package `app.tekit`, download URL
`https://api.changyan.com/tekit/apk/<md5>.apk`, and `rating=5.0`. It borrows `NAME`/`TYPE` from a
random other catalogue row (fallback `tekit`/`0`), and `icon` stays NULL.

The daemon exposes three catalogue methods: `mdm.rowWrite` upserts one row, `mdm.rowDelete`
deletes every row of one package and refreshes mdmservice, and `mdm.apps` returns the store view
(one row per package plus the installed version). None of them installs or uninstalls a package.

`mdm.reconcile` remains a daemon method that deletes rows inside the supplied `scope` that are not
managed and not tekit, then re-asserts the self row; a managed package with no row is returned in
`missing`. The App's current handshake sends no `mdm.reconcile`; the explicit application-list
update below is a separate path.

The App-side application list
([`AppListSync`](../app/src/main/kotlin/app/tekit/AppListSync.kt),
[`MdmApi`](../app/src/main/kotlin/app/tekit/MdmApi.kt),
[`ApiClient`](../app/src/main/kotlin/app/tekit/ApiClient.kt),
[`AppListDecoder`](../app/src/main/kotlin/app/tekit/AppListDecoder.kt)) reads the OEM login via
`ifly.login`, builds the signed V7 form request, and sends it through
[`BootNetworkRelay`](../app/src/main/kotlin/app/tekit/BootNetworkRelay.kt) when the boot network is
present. The relay sends the request over the pinned private TLS listener to the boot host's
passthrough, which forwards it to `api.changyan.com` over verified HTTPS and returns the origin
response; this avoids the public rewriter's deliberate V7 403. Without a boot network `ApiClient`
posts directly to the origin with `Proxy.NO_PROXY`. If the status probe misses but the direct answer
is the boot rewriter's plain `403 Forbidden`, `ApiClient` retries once through the private
passthrough with a short timeout; a failed retry reports the original 403 and the passthrough error.
The decoder keeps only the elements whose `devModels` contains this device's `Build.MODEL` and whose
`proIds` contains the login's `userInfo.grantType`; an empty or missing array does not restrict. A
package left out this way is absent from the upload, so an existing catalogue row of it is a deletion
candidate like any other absent package. The decoder normalises the other fields (trimmed text,
lower-case hashes, defaults for missing values, aliases) and skips entries that cannot become a
catalogue row ([04-api-server](primitives/04-api-server.md#45-响应解码与校验)). The direct path bounds
the compressed response at 4 MiB and its decompressed body at 16 MiB; the passthrough frame carries
at most 32 MiB and its decoded body at most 16 MiB. Both stream one gzip payload through a pipe as
`mdm.appListPlan`, then re-upload the same list for `mdm.appListApply`. Plan is read-only and computed
against the current catalogue; apply recomputes it and executes only the selected
`(package, change)` keys, always re-asserting the self row.

The payload carries `dataList` and `keepPackages`; `keepPackages` is
`managedApps + mdmScope + installClaims`. Every current row absent from `dataList`, not in
`keepPackages` and not `app.tekit` is a `DELETE` candidate, including OEM rows: the update list is
the catalogue sync, and the review decides which deletions are applied. The `Apps` page's system tab
is the UI for this flow and for the catalogue rows themselves.

## VPN, rewriter and proxy

### VPN

The Managed Primary runs the VPN core: it owns the profile, rules, rewriter, master switch and one
mihomo core, and its `VpnService` serves the managed user. The main-user Companion is a daemon-like
role, not an independent product App: its process-level `VpnProcessMode` selects the forwarder. It
owns no VPN profile, rules, rewriter or switch; it establishes the main-user TUN, offers the
descriptor with its token to the daemon and follows the main user's always-on VPN selection. A
process-level `VpnProcessMode.forwarder` is true only for the Companion; Primary and Unsupported run
with it false. The Managed Primary's `vpnWanted` is the VPN source of truth; the Companion does not
read its local profile or `vpnWanted` as a VPN switch.

The Managed Primary's core service consumes the offered descriptor as a second TUN inbound and
keeps its own top-level TUN and rewriter. The core's `MihomoCore` passes `Metadata.InName` to its
four-argument `ConnectionOwnerResolver` (`DEFAULT-TUN` for the managed user's TUN and
`companion-tun` for the second TUN). The public `ConnectionOwners`, registered only while the core
VPN runs with process lookup enabled, resolves `DEFAULT-TUN`, a null name and any other name for
the current user through the three-argument local path. For `companion-tun` it calls the
App-installed `CompanionOwnerBridge` (`DaemonCompanionOwnerBridge`), which makes the synchronous
typed `resolveCompanionOwner` call with a 5 s timeout. The daemon accepts that call only from the
primary session, requires a companion session, and resolves by calling the main-user provider's
`resolveOwner`; the Companion resolves the package with the main-user Context's `ConnectionOwners`
three-argument path. A missing bridge, unknown package, refusal, missing companion session, failure
or timeout is unknown and does not fall back to Managed resolution. Each lookup is one synchronous
provider open and call on the daemon thread, not a cached table snapshot.

Merged dual-end VPN status and UI state is not implemented; real-device token replacement, daemon
reconnect, descriptor lifetime and the two-end forwarder/core path are not verified. The JVM unit
tests do not cover the cross-user provider/owner path, `ConnectivityManager`/`/proc/net`, or device
path. Without a Companion the Primary's core starts independently for the managed user, but the main
user has no VPN.

[`TekitVpnService`](../vpn/src/main/kotlin/app/tekit/vpn/TekitVpnService.kt) is the App's
`VpnService` for both process modes; in core mode all TLS/rewrite work runs in the App process.
`VpnController` is the single control and state entry: `Stopped`, `Starting`,
`Running(controller, secret, rewriterPort)`, `Failed(message)`, plus `KernelReloadState`. `start`,
`stop` and `reload` are serialized on one worker thread.

On core start the service declines before user unlock, enters the foreground, requires the
`VpnService.prepare` consent intent and the App's published `VpnConfig`, requires the compiled
rewriter certificate, prepares `files/mihomo/` and reads `profile.yaml` (the built-in default when
absent), installs the metacubexd assets, starts `RewriterServer` in CONNECT mode, establishes the
TUN and starts mihomo. The TUN is:

- IPv4 `172.19.0.1/30`, IPv6 `fdfe:dcba:9876::1/126`, MTU 9000, DNS `172.19.0.2`;
- routes `0.0.0.0/0` and `::/0`, non-blocking, unmetered on Android 10+;
- every app captured except `app.tekit`, so the App's own sockets do not loop back.

The controller is `127.0.0.1:9097` with a random 16-byte hex secret. mihomo serves the dashboard at
`/ui`; the App opens `http://127.0.0.1:9097/ui/#/setup?hostname=127.0.0.1&port=9097&secret=…` in a
GeckoView session.

The mihomo kernel (`:proxy`, mihomo v1.19.34) merges the user's profile
([`profile.go`](../proxy/src/main/go/profile.go)): it removes `tun`, all inbound ports, `listeners`,
`secret`, `interface-name`, `routing-mark`, `external-controller*` and `external-ui*`; sets a
top-level gvisor TUN on the detached fd, with MTU 9000, `dns-hijack: any:53`, TLS/HTTP sniffing and
fake-ip DNS when absent; forces `external-controller`, `secret` and `external-ui`; appends an HTTP
proxy `tekit-rewriter` at the rewriter port; and prepends one rule per rewriter host pattern,
targeting `tekit-rewriter`. `find-process-mode: off` is set when process lookup is disabled.

When `CoreOverrides.forwardTunFd` is non-null, the same merge adds one synthetic inbound to
`listeners`: name `companion-tun`, type `tun`, `file-descriptor` set to that fd, stack gvisor, MTU
9000, inet4 `172.19.0.1/30`, inet6 `fdfe:dcba:9876::1/126`, `dns-hijack: any:53` and `auto-route:
false`. The top-level TUN is the Managed user's own TUN. Both TUNs run in the same mihomo core and
share its tunnel, rules and rewriter. A different token replaces the second inbound with the new fd
and re-applies the profile while the top-level TUN, rewriter, controller and secret stay.

The core service takes a `CompanionTunLease` (descriptor and token) before start and polls every 2 s
while running. It records the token in `forwardTunToken` and samples the channel as `Absent`,
`Offered(token)` or `Unavailable`. With no held second TUN and an offered lease it attaches the
descriptor and sets `CoreOverrides.forwardTunFd`; a held second TUN with the same token closes the
new duplicate and does not reload; a different token replaces the second TUN with the new descriptor
and re-applies the profile while keeping the top-level TUN, rewriter, controller and secret; an
absent sample with a held second TUN removes the override and detaches it; an unavailable sample or
one with no change keeps the current hold. A temporarily unavailable daemon does not remove a
descriptor the service already holds. The top-level TUN, rules and rewriter stay in place.

In the forwarder mode the service establishes only the main-user TUN, keeps its `ParcelFileDescriptor`
and stays in the foreground. Each time it establishes that TUN it creates a new UUID token and keeps
it with the descriptor. The Companion's `CompanionTunChannel` offers the descriptor with that token to
the daemon every 5 s, including after a successful offer, so a daemon that reconnects receives the
same token again; a failed offer backs off. A rebuilt forwarder service establishes a new TUN with a
token, which the core treats as a replacement. The forwarder service starts no mihomo,
`RewriterServer`, `ConnectionOwners` or `LocalAdminController` and reads no profile; the Companion
App's `BridgeProvider` lazily creates its main-user `ConnectionOwners` only for `resolveOwner`
queries. Its state is `VpnState.Running("forwarder", "", 0)`.
`STOP`, `onRevoke` and `onDestroy` withdraw the descriptor and close the service's own PFD; the
withdrawal carries no token. `reload` is ignored.

In core mode, a reload re-reads the profile and restarts the kernel with the same TUN fd,
controller, secret and rewriter port, so the interface and dashboard endpoint survive.

### VPN master switch and Boot Network

`AppState.vpnWanted` is the VPN master intent of the App process that owns that state file. For the
Managed Primary it is the VPN source of truth: the Network page master switch sets it and pushes
`DevicePolicy.vpnEnabled`, and the Primary handshake also pushes the persisted policy on attach.
The Companion does not use its own `vpnWanted` as a VPN switch; its forwarder follows the main
user's always-on selection. The per-user state files remain, and merged dual-end VPN status/UI
state is not implemented.

While `vpnEnabled` is on, the daemon's `mainEnsureEngine` writes the VPN gates in the main user:
tekit's `activate_vpn` allowed, mdmservice ignored, `app.tekit` as always-on with lockdown, and the
VPN consent dialog disabled. While off, those ensurers write nothing. These are main-user system
gates for the daemon Ensure policy; `always_on_vpn_app=app.tekit` is the selection that the
Companion forwarder follow watch reads. The switch is an op-backed control: with no daemon session
it is disabled and changes nothing. Turning it off pushes the off policy, runs the one-shot
`vpn.restore` op, and stops the core service only when the op reports no failed item; a failure
pushes the enabled policy back and leaves the switch on.

The primary session may call `vpn.restore` on a managed target. The daemon runs it against the main
user with `mainSettings`, `mainPackages` and the main App UID (the companion session's App UID when
present, otherwise the `app.tekit` UID from `mainPackages`); it clears the main user's
always-on/lockdown, restores the main App and mdmservice `activate_vpn` AppOps and restores the VPN
confirm dialog. Clearing the main user's always-on makes the Companion forwarder follow watch stop
a live forwarder. The forwarder carries no rewriter profile of its own.

Turning the switch off opens a warning with a coloured Boot Network line and a 10 s confirmation
countdown. [`BootNetworkProbe`](../app/src/main/kotlin/app/tekit/BootNetworkProbe.kt) reads the boot
host's private status over TLS with the rewriter certificate pinned, so it distinguishes a verified
boot network, a clearly unreachable one and an uncertain answer. The confirm is enabled only for the
verified state after the countdown and with a live daemon.

### Rewriter

[`RewriterServer`](../rewriter/src/main/kotlin/app/tekit/rewriter/RewriterServer.kt) binds an
ephemeral IPv4 loopback port, then tries the same port on IPv6. Here it runs in CONNECT mode; the
server also implements transparent mode (destination from ClientHello SNI or Host). It implements
HTTP/1.1 framing (Content-Length, chunked, keep-alive, `Expect: 100-continue`, HEAD/204/304) and
forwards to an OkHttp client that does not follow redirects, does not retry and does not use a
system proxy. A 421/503 origin answer is delivered to the client as 500.

[`Certificates`](../rewriter/src/main/kotlin/app/tekit/rewriter/Tls.kt) parses one PEM containing
exactly one PKCS#8 private key and a certificate chain. The service supplies one entry for
`*.api.changyan.com` read from `BuildConfig.DEFAULT_REWRITER_PEM`, which is compiled from
`develop/release/cert/iflytek.pem`; if that file is absent the VPN start fails with a readable
error. The certificate glob is case-insensitive and the first matching entry wins; the first entry
is also the fallback.

[`Rules`](../rewriter/src/main/kotlin/app/tekit/rewriter/rules/Rules.kt) is read against the current
`RewriterPolicy` on every request:

- five local-policy endpoints `teaManage`, `getUserStrategyListV4`, `getDevStrategyListV4`,
  `getLatestWOBSiteListV6`, `getAppSiteV1` served from the project's `mock/` assets while
  `useLocalPolicy` and that endpoint's switch are on;
- `/mdm/checkCodeV3` and `/mdm/sendMessageV3` served locally only while the five-minute local-admin
  window is open; serving the verify code closes the window;
- telemetry uploads (two `api.changyan.com` paths, `dcp.changyan.com/dcp-upload/upload` and
  `csmp.changyan.cn/admin/v3/log/upload`) answered with an OK body while `blockTelemetry` is on;
- `/mdm/dev/queryApplicationByConditionV7` always 403;
- `/mdm/loginWayV3` rewritten to set `data.isMessageLogin=1`, adding the field or a missing/null
  `data` object; the other response conditions match the rules reference;
- `getHidingApps` on `api.changyan.com` (`/mdm/getHidingApps`) and `xktptapi.changyan.com`
  (`/mdm/getHidingApps` and `/smdm/getHidingApps`) rewritten to the highest `level` group with
  `hidingFlag=1`, including tekit and every managed/pending package;
- everything else passes through.

The five local-policy switches (`LocalPolicy` page) and the telemetry/process-lookup switches (`Network`
page) are in `AppConfig`. `VpnConfigMapping` publishes them into the VPN snapshot; the rewriter reads a fresh
snapshot per request, so only `findProcess` needs a kernel reload. With `findProcess` on, the core
registers its `ConnectionOwners` as the mihomo owner resolver and unregisters and closes it when the
setting turns off or the VPN stops; with it off mihomo runs with process lookup disabled and no
owner lookup runs. The lookup chain is in [VPN](#vpn).

### Local admin

`LocalAdminController` owns one five-minute window. The Device page's local-admin entry requires
a connected daemon and a running VPN, opens the window, then asks the daemon to start
`com.iflytek.mdmadmin/.ui.LoginActivity` with `am start -W`. The VPN service copies `active` into
the policy per request and closes the window when it stops or when the verify code is served.

## App UI

Compose shell [`TekitApp`](../app/src/main/kotlin/app/tekit/ui/TekitApp.kt). `Navigator`
([`Navigation.kt`](../app/src/main/kotlin/app/tekit/ui/Navigation.kt)) is the only owner of the
navigation state: one `Destination` plus a saveable stack of `Route` pages opened on top of it. Back
closes the top page, then returns to `Overview`; selecting a destination closes its pages.

Destinations:

- `Overview`: one state card with the first open issue (daemon, VPN, permissions, accessibility
  service) and its action, the entry to `Status` while an issue is open, and the last errors when
  there are any;
- `Apps`: two mutually exclusive chip tabs. `我的应用` is the managed package list with the per-app
  always-run choice, APK install and uninstall. `系统应用` lists the `APP_INFO` catalogue rows that
  are not managed by tekit, with installed/not-installed/update status and install, update and
  uninstall actions; its top-right action is `更新应用列表`, which fetches the OEM list, shows the
  insert/update/delete review and the blocklist, then applies the selected rows. Uninstalling a
  system app removes the package but keeps its catalogue row;
- `Network`: the VPN master switch (disabled while no daemon session) with the disable warning and
  Boot Network probe, dashboard, config editor, process lookup, kernel reload, telemetry blocking,
  local policy, controller/secret while running;
- `Device`: USB/DocumentsUI/Bluetooth policy, local admin, density control with a 10 s confirm
  dialog; on a daemon targeting another user the density control addresses the main-user display;
- `Maintenance`: the permanent entries to `Status` and the log pages, self update, teardown. The
  uninstall plan lists every step with its availability; without a daemon the daemon steps are greyed
  out and a manual sequence uninstalls each managed app, then tekit. A failed full teardown opens a
  dialog with the failed steps.

Routes:

- `Status`: the manual daemon activation section with the direct command and its engineering-mode
  shortcut, the VPN state leading to `Network`, the four permission gates and their repair, session
  facts, stop;
- `LocalPolicy`: the local-policy switch and the five endpoint switches;
- `Logs`, `LogSettings`: the log stream beside its events, and the collection switch, the triggers
  with their line windows, the buffer size and clearing;
- `Proxy` (metacubexd) and `Config` (mihomo profile editor) take the whole window and hide the
  navigation.

Layout and components:

- from 600 dp window width the navigation is a `NavigationRail`, below it a bottom `NavigationBar`;
  pages with a secondary column show both columns from 760 dp content width;
- `Apps`, `Device` and `Maintenance` show a notice leading to `Status` while no daemon is connected;
- [`TekitIcons`](../app/src/main/kotlin/app/tekit/ui/TekitIcons.kt) maps every icon by role to the
  Material TwoTone set; screens take icons only from there;
- APK install and self update use the App's own `FilePickerDialog` (direct external-storage browser
  for the target ROM): install accepts `.apk`, `.apks`, `.apkm` and `.xapk` files, self update
  accepts a whole `.tar.zst` or any of its volumes and opens a volume picker when the next one is needed.

`InstallActivity` shows one centered card over the app that opened the file
([`InstallScreen`](../app/src/main/kotlin/app/tekit/ui/InstallScreen.kt)): icon, name, package and
version change stay in place while the status area and the buttons follow the stages inspect, confirm,
install and result. The split tag shows the selected and total count and opens the split list inside
the card; a failed bundle install offers the same list. The card's color scheme is built from the app
icon's color, and it cannot be dismissed while an install runs. The Activity's filters accept the APK, APKM and XAPK MIME types, the four file extensions
with any or no MIME type, and `application/octet-stream` from the system download and media providers,
whose URIs carry no file name.

The App's package label is `AAA_core`; its Activities carry tekit labels. `MainActivity` is the
launcher entry (`MAIN`/`LAUNCHER`, label `tekit`): it has no window, opens `SettingsActivity` only
when the process role is `PRIMARY`, and finishes. `SettingsActivity` is the Primary settings shell;
the bootstrap starts it in the managed profile with the installer appConfig extra, and it hosts the
Compose shell only in a `PRIMARY` process. `DockActivity` is the exported `ASSIST` entry and
finishes without composing a board; the daemon sets `Settings.Secure.assistant` to it. The dock
package and its history/cache code are not on the current UI path. The daemon exposes `tasks.recent`,
`tasks.start`, `tasks.remove`, `usage.foreground` and `openTaskSnapshot`; no current UI consumes
them.

### Log collection

Log collection is App-owned; the daemon writes bytes into pipes and keeps no log file or
configuration. While enabled, the App holds one `logcat -b all -v threadtime` pipe from the daemon.

- **Stream**: [`LogBuffer`](../app/src/main/kotlin/app/tekit/logs/LogBuffer.kt) stores one stream
  with gaps in the binary file `/sdcard/tekit/logbuffer`, a ring of 16 KiB blocks that hold whole
  lines only. Its size is 16, 64, 128 or 256 MB (default 64). When it is full the oldest block is
  dropped, and an event goes with its last line. The App opens it after the first unlock, once shared
  storage is mounted.
- **Events**: a trigger is `BOOT`, `MANUAL`, a keyword or a preset. Each has its own window of logcat
  lines: 100 to 10,000 lines before it or the whole system buffer, and 100 to 1,000 lines after it
  (default 1,000 and 500). [`LogSession`](../app/src/main/kotlin/app/tekit/logs/LogSession.kt) keeps
  the longest lookback in memory and stores lines until every open event has left its window. Events
  may overlap and share their lines. The same trigger firing inside its own open window adds a node
  to that event and restarts the count of lines after it.
- **Whole buffer**: such an event also reads `logcat -d` through a second pipe and stores the lines
  the stream does not have yet.
- **Kernel lines**: dmesg is read while an event is open and covers the time range of the stored
  logcat lines. [`KernelClock`](../app/src/main/kotlin/app/tekit/logs/LogParsing.kt) turns the seconds
  since boot into wall-clock time through the uptime; `~` marks a time that is approximate.

The `Logs` page shows the stream with both sources interleaved by time and a note at every gap. The
waterfall on its left draws each event as a thin line in its own color on the same axis, with a dot
where it fired: a dot jumps to the triggering line, any other place to the line at that height, and a
shaded band marks the part on screen. From 600 dp the events carry labels. The filter by source, level
and keywords is kept in `logFilter`; triggering lines pass every filter. The selected event opens in
another app as plain text through
[`LogContentProvider`](../app/src/main/kotlin/app/tekit/logs/LogContentProvider.kt)
(`content://app.tekit.logs/…`), which renders its lines under the current filter while they are read
and writes no file.

## Build, test and release

The build prerequisites, the debug build and the JVM test command are in the
[README](../README.md#build-and-test); signing, packaging and uploads are in [release.md](release.md);
the host installer is in [bootstrap.md](bootstrap.md). The product-level facts they share:

- `app/build.gradle.kts` and `daemon/build.gradle.kts` carry the same version, which the daemon reports
  in `system.hello` ([Version identity](contracts.md#version-identity)).
- Debug APKs ship only `x86_64`, release APKs only `arm64-v8a`; `:proxy` builds `libmihomo.so` with Go
  and the NDK.
- R8 runs on the release (`isMinifyEnabled = true`); `app/proguard-rules.pro` holds the keep rules,
  keeps the tekit class and member names, and keeps source file and line number attributes for
  retracing with the release mapping file.
- The Android modules have JVM unit tests only (no `androidTest`); the boot host has Node tests.
- `:vpn` compiles `develop/release/cert/iflytek.pem` into `BuildConfig.DEFAULT_REWRITER_PEM` (see
  [Rewriter](#rewriter)), and the composite package `tekit-<versionName>-<versionCode>.tar.zst` carries the same APK under
  `tekit/update/tekit.apk`, which is what [self update](#self-update) reads.
