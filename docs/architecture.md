# tekit architecture

Current design of this tekit project: one APK, one App process, one uid-1000
`app_process` daemon, the shell-side bootstrap helper and the Companion recovery entry. Contracts are in
[contracts.md](contracts.md); install and boot-host details are in [bootstrap.md](bootstrap.md);
release and upload steps are in [release.md](release.md).

## Primitive reference

[`primitives/`](primitives/README.md) is the OEM/Android capability reference the daemon, bootstrap
and rewriter are built on: external providers, mdmservice, install sessions, the OEM API signature,
device-state keys, the vendor engineering mode, hidden-API stubs, rewriter routes and certificates,
the system Context, the bridge, and the SELinux boundary. It documents the platform primitives, not
this project's own decisions; process roles, wire contracts and state ownership stay in this
document and [contracts.md](contracts.md).

## Processes and roles

| Role | Process / entry | UID | Started by | Owns |
| --- | --- | --- | --- | --- |
| Main App | `app.tekit` in user 0: `TekitApplication` / `RuntimeService` / `DockActivity` / `SettingsActivity` / `HydrationActivity` / `InstallActivity` / `TekitAccessibilityService` | app UID | explicit component starts, assistant, bootstrap `am start`, boot receiver, package replacement, accessibility bind | `app-state.json`, operation execution, UI, bridge provider, activation, VPN/rewriter/proxy, network, dock, logs |
| Companion App | `app.tekit` in its Managed Profile: `CompanionActivity` and `BridgeProvider` | app UID of the profile | explicit Companion component start, daemon bridge attach | manual engineering-mode recovery entry and its AppSession |
| `tekit-daemon` | `app_process` with `--nice-name=tekit-daemon`, `app.tekit.daemon.DaemonMain [--replace] [--jump-engineermode] [--open-companion]` | System app ID 1000 in user 0; an app-ID-1000 process in another user with `--jump-engineermode` opens user 0's engineering mode and exits | Main's accessibility activation, installer daemon replacement, Companion's engineering-mode command, or daemon update/restart | system services, OEM providers, installs, policy, display, recents/usage, log pipes, hydration, teardown |
| `tekit-adb` | `app_process`: `BootstrapMain` | 2000 | `boot/installer` over adb | self `APP_INFO` row, Main install, Companion provisioning, shell settings, installer appConfig |

Host-side boot and release tooling (`boot/installer`, `boot/rewriter`, `tools/release/package.js`)
run on the build machine, not on the device. There is no host or adb hydrate entry.

The App and the daemon run from the same APK. The engineering-mode `app_process` command passes the
installed APK as `-cp <apk>` and names `app.tekit.daemon.DaemonMain`, which accepts
the options `--replace`, `--jump-engineermode`, and `--open-companion`. The App's activation
command sends no option ([`DaemonCommand`](../app/src/main/kotlin/app/tekit/client/DaemonCommand.kt));
the update/restart path spawns the new daemon with `--replace` and sets `CLASSPATH` to the installed
APK; the installer sends `--replace`; Companion's single engineering-mode command sends
`--replace --jump-engineermode --open-companion`. Without `--replace`, a starting process asks the
holder to attach again and exits 0. With `--replace`, the new process takes the instance even when a
holder from any build exists.

[`DaemonMain`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt) checks its uid before any
`setsid`, Looper or runtime work. An app-ID-1000 process in user 0 runs. An app-ID-1000 process in
another user with `--jump-engineermode` calls `IActivityManager.startActivityAsUser` to open
`com.sprd.engineermode/.EngineerModeActivity` in user 0 and exits 0; a failed start logs and exits
1, and the jump process never takes the instance lock, creates a bridge or changes state. Every
other uid exits 1. `com.sprd.engineermode` has `sharedUserId=system`, so its uid follows the user:
1000 in user 0 and 101000 in the Managed Profile (app ID 1000 in both).

The Companion bridge always targets the user returned by
`CompanionProfile.ownedUserId(system)`.

`tekit-daemon` startup order
([`DaemonRuntime.start`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt)):

1. `DaemonMain` runs the uid decision, then `setsid`, `Looper.prepareMainLooper` and sets the
   process name.
2. Bind the abstract-socket instance lock. If another instance holds it, take the instance over or
   ask the holder to attach again and exit 0 (see [Instance handoff](#instance-handoff)).
3. `ActivityThread.systemMain().getSystemContext()`; failure is fatal.
4. Build the provider, settings, catalogue, helper-policy, AppOps, display, task and login
   primitives, register handlers, build the Main bridge and, when the named profile exists, the
   Companion bridge. Both bridges keep trying to attach. The hydration state starts in an internal
   probing phase that reports `APP_READY` provisionally: Main's attach reply decides `HYDRATED` or
   `APP_READY` from the App's `notHydrated`; if only Companion attaches, its package binder reads
   whether Main is hidden in user 0 (`NOT_HYDRATED` or `APP_READY`), retrying a failed read every
   second. Main's declaration wins over later Companion probes. A daemon that connects to neither
   remains in probing and retries indefinitely; it does not check whether the App exists.
5. On every Main attach while `HYDRATED`, `BootCoordinator` measures the display baseline once per
   process; the App writes the self MDM row and the install whitelist through the owned-row path.
   A Main attach that declares `notHydrated=true` while the daemon is `HYDRATED` pauses
   reconciliation and clears the cached policy before publishing `APP_READY`.
6. The daemon reconciles device settings once it is `HYDRATED` and has received Main's policy.
   In `APP_READY`, it stages the policy for hydration completion.

The daemon has no boot service and no root; Main's activation, Companion's engineering-mode command and the
daemon's own update/restart path are its starts.

`tekit-adb` reads the pushed APK metadata with the shell `PackageManager`, writes the row script to
`/sdcard/tekit/row.sh`, drives the vendor engineering mode to submit
`/system/bin/sh /sdcard/tekit/row.sh` as uid 1000 and waits for `/sdcard/tekit/row.status`, writes
the install whitelist, installs the App with a shell-owned PackageInstaller session, grants its
storage permissions, provisions SPRD startup allowlists on the Android 9 CB-C8-STU, and provisions
the Companion profile. It requests daemon replacement through
engineering mode, allows `android:activate_vpn`, enables the accessibility service and starts Main
with the opaque installer appConfig extra. See [bootstrap.md](bootstrap.md).

Profile provisioning runs in `BootstrapMain` as uid 2000. It creates or adopts the single profile
named `tekit companion`, using the system-package allowlist to compute
`createProfileForUserEvenWhenDisallowed`'s disallowed packages. It calls hidden
`IPackageManager.installExistingPackageAsUser` for `app.tekit` and starts the profile in the
background through `IActivityManager`. The App declares no
`MAIN`/`LAUNCHER` entry in either user; `DockActivity`, `SettingsActivity`, `HydrationActivity`,
`CompanionActivity` and `InstallActivity` are exported and started explicitly.

The single APK has two App roles derived from the Android user. Main-only components return
without starting runtime work in Companion; `CompanionActivity` returns in Main. The bridge keeps
the shared AppSession shape and binders. Its reply adds the App role and user id, and daemon RPC
and AIDL dispatch allow Companion only read-only system status plus `system.hydrateMain`.

## State ownership and bring-up order

The App is the sole owner of product configuration and state. `app-state.json` holds the user's
configuration, managed and scoped packages, install claims, disguise assignments,
display record, self-update phase and the `notHydrated` flag; the log buffer, mihomo profile and
dock history are also App-owned.

The daemon keeps only derived, disposable in-memory data needed to serve RPCs and to bring tekit up
before the App is available: the bridge binders, the last self `APP_INFO` row, the App's last
`DevicePolicy`, the hydration state and the display baseline. It persists no state file, keeps no
catalogue rows of other packages, no hidden-package set and no hydration configuration. A row the
App needs is rebuilt by the App from its own state and the installed packages. The boot helpers are
stateless as well: the row script, logs and markers under `/sdcard/tekit` are operational
artifacts, not state.

The dependency is one-way: the App supplies, the daemon consumes. The daemon has no package-service
lookup and needs the App's bridge for the package manager binders; it cannot apply the App's policy,
restore owned rows or drive hydration without the App. Bring-up therefore goes from coarse to fine:

1. Ensure the App is installed. An absent App cannot provide the installed APK classpath for the
   daemon or the package binder; installing it is the installer's bring-up.
2. Start the daemon. Companion's visible AppSession supplies the package binder that lets the
   daemon unhide Main in user 0; activation does the same for a normal first start.
3. Hand control to Main once its bridge attaches. Main pushes its configuration and runs
   the state-dependent work: device policy, owned rows, the package list it asks to
   unhide, and hydration completion.

Bring-up paths do not reconstruct App configuration from daemon-side snapshots or side files; the
App applies its own state after it is running.

## Module graph

`settings.gradle.kts` includes:

```text
app -> protocol, bridge, activation, adb, daemon, vpn, proxy
daemon -> protocol, bridge, hidden-api (compileOnly)
adb -> activation, protocol, bridge, hidden-api (compileOnly)
bridge -> hidden-api (compileOnly)
vpn -> rewriter (api), proxy, protocol
rewriter -> okhttp (api), protocol
```

| Module | Package | Responsibility |
| --- | --- | --- |
| [`protocol`](../protocol/build.gradle.kts) | `app.tekit.protocol` | Pure JVM: `Endpoints`, `Methods`, strict DTOs, frames, error vocabulary, handler dispatch |
| [`hidden-api`](../hidden-api/build.gradle.kts) | `android.*` | Compile-only stubs of `ServiceManager`, `IActivityManager`, `IActivityTaskManager`, `IContentProvider`, package installer/manager interfaces, `IWindowManager`, `UiAutomation`, `SystemProperties`, `IPowerManagerEx` |
| [`bridge`](../bridge/build.gradle.kts) | `app.tekit.bridge` | The two AIDL interfaces and the SPRD power service adapter |
| [`activation`](../activation/build.gradle.kts) | `app.tekit.activation` | Pure-Kotlin UI tree model, `EngineerModeAutomator` and the accessibility/`UiAutomation` adapters |
| [`daemon`](../daemon/build.gradle.kts) | `app.tekit.daemon` | Runtime, lifecycle, hydration, bridge, system primitives, MDM catalogue, policy reconciliation, install, update, teardown, log pipes |
| [`adb`](../adb/build.gradle.kts) | `app.tekit.adb` | `BootstrapMain`, APK metadata, self-row command, Companion provisioning, shell-owned installer/settings/AppOps, `am` runner |
| [`app`](../app/build.gradle.kts) | `app.tekit` | Compose UI, product runtime, state, daemon client, activation controller, bridge provider, dock, logs |
| [`vpn`](../vpn/build.gradle.kts) | `app.tekit.vpn` | `VpnService`, TUN, controller state, mihomo profile/config store, connection owners, local-admin window |
| [`rewriter`](../rewriter/build.gradle.kts) | `app.tekit.rewriter` | CONNECT/transparent HTTP rewriter, TLS certificate selection, rules and response rewrites |
| [`proxy`](../proxy/build.gradle.kts) | `app.tekit.mihomo` + Go | Vendored mihomo kernel built into `libmihomo.so`; JNI Kotlin facade |
| [`okhttp`](../okhttp/build.gradle.kts) | OkHttp 5.5.1 fork | Vendored OkHttp without the certificate blocklist; used by the rewriter. Library, not a product layer |
| [`boot`](../boot/README.md), [`tools`](../tools) | host | Pure-JS installer and rewriter, `tools/release/package.js` |

In the App, `catalog` owns catalogue mapping and synchronization, `install` owns package
selection and install UI state, `network` owns OEM requests and transport, and `update` owns
update package parsing and self-update recovery.

## App ↔ daemon bridge

The daemon reaches the App; the App never binds it. The App exports a ContentProvider with
authority `app.tekit.bridge` ([`BridgeProvider`](../app/src/main/kotlin/app/tekit/BridgeProvider.kt)).
Only callers with Android app ID `1000` may call its `attach` method. The daemon opens the provider
through `IActivityManager.getContentProviderExternal`, sends its `IDaemonService` binder, pid, uid and
protocol version, and receives the package binders, the `window`, `activity_task` (Android 10+) and
`usagestats` binders, plus the App APK metadata. The App keeps the daemon binder in
[`DaemonRegistry`](../app/src/main/kotlin/app/tekit/DaemonRegistry.kt), links death on both sides,
and falls back to a superseded attachment while a handoff is in progress. The registry publishes
attachment and death notifications in state-change order. A death observed during registration
rejects the candidate attachment. The daemon publishes the
session only in `DaemonRuntime`: `onAppAttached` builds the package and installer wrappers and sets
the session, `onAppDetached` withdraws it, and `DaemonServer` serves calls only while it exists. The
package binder from the last attachment is retained after detach for a daemon-led hydrate; it is
never an RPC capability. Main's attach reply carries the App's persisted `notHydrated`; the App
waits up to 5 s for its asynchronously loaded state and fails the attach (which the daemon retries)
instead of replying with an unloaded default. Companion's reply carries no hydration declaration.

Only the attached App uid may call the daemon. Every reply is a JSON frame on the one-shot
callback; the method table, attach keys and frame shapes are frozen in [contracts.md](contracts.md).
Every call is `oneway`; work runs in the daemon's IO coroutine scope, not on the binder thread. The
only synchronous AIDL transaction is `openTaskSnapshot`.

Main runs each handshake against one daemon binder. Its
[`DaemonSession`](../app/src/main/kotlin/app/tekit/client/DaemonSession.kt) negotiates the protocol and
keeps subsequent calls bound to that peer. A replacement attachment starts its own handshake.
[`DaemonHandshakeCoordinator`](../app/src/main/kotlin/app/tekit/client/DaemonHandshakeCoordinator.kt)
owns attachment, refresh, readiness retry, suspension and stop scheduling. Requests refer to the
peer that was current when they were submitted. Policy sends share one lock and read the latest
published App configuration after acquiring it.

FD rules: the App owns a descriptor until the call, then closes it; the daemon closes its received
descriptor after the handler and before the reply; handlers that read an upload use a duplicate, so
each descriptor has exactly one close on each side. A log stream sink transfers ownership to the
stream once accepted.

## Instance lock and lifecycle

The single-instance lock is the abstract socket `app.tekit.daemon`
([`DaemonLock`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt)). A connection with no
byte is a probe; `0x41` asks the daemon to attach to the App; `0x48` asks it to request a hydrate
conversion and is answered with one ack byte (`0x01` a conversion is scheduled, `0x02` the daemon
is already `HYDRATED` or `APP_READY`, or a conversion is running or pending, `0x03` unavailable);
`0x59` asks it to yield. Callers with Android app ID `1000` may
send all requests. The attached App's full UID may send attach and hydrate. The App only probes:
a refused connect tells it that no daemon exists. `DaemonLock.acquire`
distinguishes "another instance holds it" (probe answers) from a real bind failure, which the
runtime treats as fatal.

[`Lifecycle`](../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt) owns the only
`DaemonState` transition: `STARTING -> SERVING <-> EXCLUSIVE(op) -> STOPPING`. A mutating method
takes the instance for up to 5 s and is refused with `UNAVAILABLE` while another exclusive runs or
the instance is starting/stopping. `system.stop` moves to `STOPPING` immediately and exits after a
500 ms reply grace; a successful teardown schedules its self-uninstall 1 s after the reply, and the
daemon shuts down after the uninstall completes; a failed `system.restart` keeps the old instance
serving. Exit hooks are bounded at 10 s
each and release the bridge, device policy loop, display trial and hydration jobs.

### Instance handoff

Self-update RPCs and `system.restart` replace the daemon with a process started from the installed
APK; the App's activation is not involved. The running instance keeps the lock and keeps serving
while the new `app_process` starts, because the first start from a freshly installed APK can take
many seconds. Steps ([`Handoff`](../daemon/src/main/kotlin/app/tekit/daemon/Handoff.kt)):

1. The running instance spawns `DaemonMain --replace` and waits up to 120 s. Calls that arrive
   meanwhile share the outcome.
2. The new process finds the lock held, builds its runtime and pushes its binder into the App, for up
   to 30 s. The App holds both daemons from here on, so it is never disconnected during the handoff.
   Calls to the new daemon wait until it has published its session.
3. An App process that outlived the package replacement runs the replaced APK. The attach reply shows
   it (`processSourceDir` is absent or differs from `sourceDir`, or the App refuses the attach), and
   the new process ends it once with `killApplicationProcess`; the next attach starts the App from
   the installed APK. The system then restarts the App's services and reconnects its accessibility
   service. A persistent App process is left running until step 6, because the system would restart
   it from the replaced APK and the running instance may keep tekit in the persistent-app list.
4. The new process sends the yield request once and retries the bind for up to 35 s.
5. The yield request ends the wait: the running instance sends its reply, runs its exit hooks and
   exits, which frees the lock.
6. The new process binds the lock and starts serving. For a persistent App process that runs the
   replaced APK it removes tekit from the persistent-app list and drops the process record with
   `killUid`; the App may crash on start before the system gives that record up and starts it from
   the installed APK. If the list cannot be changed the process is left alone and the failure asks
   for a device restart. The new process then attaches to the App to publish its session.

If the new process dies or never asks, the running instance stays in charge and reports the failure.

`--replace` is the only way a new process takes the lock from a live holder. The installer uses it
after installing an APK; the self-update/restart path uses it when spawning `DaemonMain --replace`;
Companion's engineering-mode command is `DaemonMain --replace --jump-engineermode --open-companion`.
A start without `--replace` requests a reattach and leaves the holder in charge. When two daemons
are attached during a handoff, `DaemonRegistry` uses the latest one and falls back to the survivor
when that one exits.

## Dehydrate and hydrate

[`Hydration`](../daemon/src/main/kotlin/app/tekit/daemon/Hydration.kt) owns one in-memory
`HydrationState` with three values:

| State | Meaning |
| --- | --- |
| `HYDRATED` | Main is visible and its attach reply declared `notHydrated=false`; the App has completed its hydration. |
| `APP_READY` | Main is visible but hydration is not confirmed: the App declares `notHydrated=true` or has not completed, or Main has not attached yet. |
| `NOT_HYDRATED` | Main is hidden in user 0 (`isApplicationHidden(app.tekit, user 0)`). |

After startup the state is in an internal probing phase that is reported as `APP_READY`. Both
AppBridges keep trying to attach. Main's attach reply carries the App's persisted `notHydrated`:
`false` makes the state `HYDRATED` and `true` makes it `APP_READY`. Once Main has declared, later
Companion probes do not change the state. If only Companion attaches first, the daemon uses the
Companion-supplied package binder to call `isApplicationHidden(app.tekit, user 0)`; a failed read is
retried every second. Hidden makes the state `NOT_HYDRATED`, visible makes it `APP_READY`. When
neither bridge connects, the daemon stays in probing and retries indefinitely; it does not check
whether the App exists.

The daemon's hydration gate accepts the full method table only in `HYDRATED`. In `APP_READY` it
accepts `system.hello`, `system.status`, `system.hydration`, `system.stop`, the hydration handshake
methods (`system.policyV2`, `system.policy`, `system.permissions`, `mdm.apps`, `mdm.ownedWrite`, `mdm.reconcile`,
`display.cancel`, `tasks.recent`, `tasks.remove`), the hydrate completion methods
(`system.hydrateApply`, `system.hydrateApps`, `system.hydrateComplete`) and `system.hydrateMain`. In
`NOT_HYDRATED` it accepts only the four status methods, `system.dehydrate` and
`system.hydrateMain`. The independent AIDL entries (log streams and `openTaskSnapshot`) serve only
in `HYDRATED`.

While the App is not hydrated, its hydration observer (`ProductRuntime.observeHydration`) owns
the rest of recovery. Main starts the observer on process startup and wakes it when the daemon
attaches. On `APP_READY` the observer pushes the device policy, restores the App's MDM rows using
its saved state and the installed packages, and sends `system.hydrateApply` with the package plan. During that
exclusive call the daemon checks that every target has a catalogue row before restoring package
visibility, and completes hydration and resumes reconciliation when all items succeed. The two-step
`system.hydrateApps` then `system.hydrateComplete` contract serves peers without
`system.hydrateApply`; `system.hydrateComplete` requires the App's policy and moves `APP_READY` to
`HYDRATED`. The daemon resumes reconciliation with the staged policy and runs the boot coordinator
for the attached Main session. A failed restore keeps the state `APP_READY` and the App retries.

`system.dehydrate` is accepted only in `HYDRATED`. The App holds the package-operation lock from
the suspension check through the reply and persists `notHydrated = true` before sending the plan.
It declines suspension while another package workflow owns the lock. Package mutations check the
persisted suspension state after acquiring the lock. The daemon resolves its one named managed
Companion profile before starting the transition. `beginDehydrate()` moves the state to `APP_READY`; the
reply acknowledges the transition and lists cleanup failures, and a missing reply leaves the App
observing the daemon's hydration state. The daemon pauses reconciliation, clears the cached policy, and then:

1. Releases tekit's system associations through the shared restore primitives: accessibility,
   always-on VPN/lockdown, VPN presentation and confirm dialog, Assistant, DocumentsUI,
   persistent-app entries and a display trial. It rebuilds a persistent Main process as ordinary
   before hiding Main.
2. Hides every requested package, then Main's `app.tekit`, in user 0 only. The same package in the
   Companion user is not hidden. A package whose hide fails keeps its catalogue row.
3. Removes the helper rows of the requested packages and the install-whitelist entries of the
   packages this run hid, Main included. A package whose hide failed keeps its row and its entry.
4. Deletes the `APP_INFO` rows of the requested packages it hid, Main's own self row included, and
   refreshes mdmservice.

`finishDehydrate(mainHidden)` ends cleanup in `NOT_HYDRATED` when Main was hidden and otherwise in
`APP_READY`. A hydrate request that arrives during dehydrate is kept pending and, if Main ends
hidden, starts the conversion after cleanup; a conversion job and dehydrate never run together. The
daemon stays alive with policy reconciliation paused. Rows of packages that stayed visible remain in the provider.
`fromActionKey` requests a “脱水” toast on entry. A failed hide leaves Main visible and the state
`APP_READY`, where the App's recovery runs again.

MDM ignores hidden packages, so a hidden package can lose its row without being uninstalled. A
package that stayed visible keeps its row, and with it a disguise target the App can still use. The
App's normal app list and configuration remain the source of truth; the App rebuilds its owned rows
from its own state and the installed packages during hydration.

The daemon keeps independent Main and Companion AppSessions at the same time. Companion's package
binder is available whether or not Main is still running. A hydrate request is one of: the
Companion RPC `system.hydrateMain`, the instance lock's `0x48` byte, or three short Action Key
presses in `NOT_HYDRATED`. A request while probing is kept pending and answered `ALREADY`.
`NOT_HYDRATED` starts one exclusive conversion job (ack `SCHEDULED`, `0x01`), and
`APP_READY` or `HYDRATED` answers `ALREADY` (`0x02`). `system.hydrateMain` requires the Companion
role: in `NOT_HYDRATED` it schedules the conversion, in `APP_READY` it is an idempotent success, and
in `HYDRATED` it is `UNAVAILABLE`. `Hydration.runHydrate` holds the exclusive gate and calls
`restoreTekit`:

1. Creates tekit's self MDM row from the installed APK metadata (the bootstrap's self row values:
   fixed app id, name, type and rating; the APK's version, signer, md5 and size), adds its
   install-whitelist entry and refreshes MDM.
2. Starts the Network Kill Loop, which sets the system private DNS hostname to `127.0.0.1` in
   hostname mode and calls `IActivityManager.killUid` on mdmservice's uid, with a 100 ms delay
   between iterations.
3. Unhides Main in user 0 through the attached session's package binder (Companion's while
   Main is hidden).
4. Reconciles the VPN settings synchronously (AppOps, consent dialog, VPN icon, always-on VPN with
   lockdown), then stops and joins the Network Kill Loop; private DNS returns to `opportunistic`
   with no manual hostname.
5. Publishes `APP_READY` and requests a bridge reattach, which can start Main in the background.

A `restoreTekit` failure records the error and leaves the daemon `NOT_HYDRATED`, ready for another
request. The conversion is not atomic and has no timeout rollback or persisted phase. Continuing
from `APP_READY` does not rerun the kill loop, the unhide or the VPN ensure. On Android 9, after a
successful conversion and while Main is still unattached, the daemon retries starting
`HydrationActivity` in user 0 for five seconds; that Activity is a full-screen 10% gray overlay
that keeps Main in the foreground until `ProductRuntime` clears `notHydrated`. A failed first launch
shows a “请触摸屏幕” toast. If Main is still unattached, the daemon opens Companion in its profile
with the touch prompt and retries for another five seconds. Both launch windows run outside the
exclusive gate. Exhausting them leaves Main visible in `APP_READY`. Main continues the pending
operation when its process returns and attaches.

The App owns the `notHydrated` holder in `app-state.json`. While it is true, Main Activities finish
without displaying product content and `ProductRuntime` runs the read-only hydration observer.
Normal handshake, automatic activation, VPN, Dock, install, and log collection are suspended; the
App publishes no VPN configuration (`null`) to `VpnStateSource`, so a sticky VPN restart receives no
configuration. The normal configuration returns after the flag clears. An `APP_READY` observation
runs `recoverHydration` (policy, owned rows, `hydrateApply` or the two-step handshake). A successful
completion reply, or a `HYDRATED` observation from the daemon that received the completion request,
clears the flag. Once the clear is saved, Main calls `system.startActivity` on the completing
daemon to open Dock. A dehydrate request whose result is uncertain records that daemon, and a
`HYDRATED` observation from the same daemon clears the flag after the state has stayed `HYDRATED`
for `HYDRATION_SETTLE_MS` (6 s). `NOT_HYDRATED` clears the completion peer and the unconfirmed
request. A dehydrate call that is definitely rejected while the daemon still reports `HYDRATED`
clears the flag at once. Process startup loads the flag from disk; it does not create an
unconfirmed dehydrate request. A failed hydration keeps the flag set and the App blocked.

At the end of its normal handshake the App reads `system.hydration`: `HYDRATED` is usable,
`APP_READY` returns a retriable message and the App retries the handshake without publishing the
full connected state, and `NOT_HYDRATED` reports “tekit 已暂停”. The handshake does not call
`system.hydrateComplete`; the attach reply carries the declaration. When the daemon answers
`UNKNOWN_METHOD` to `system.hydrateApply`, or `UNAVAILABLE` for its `HYDRATING` gate, the App falls
back to `system.hydrateApps` followed by `system.hydrateComplete` on the same daemon.

Companion's only state-changing RPC is `system.hydrateMain`. `CompanionActivity` reads
`system.hydration`: it shows “tekit 已暂停” and the 恢复 tekit button only in `NOT_HYDRATED`,
“正在恢复…” in `APP_READY`, and “tekit 正在运行” in `HYDRATED`; the touch prompt is shown in
`APP_READY`. When no daemon survives, Companion runs one manual activation command through the
vendor engineering mode:

1. Companion builds `CompanionCommand.command(sourceDir)`, a thin wrapper over
   `DaemonCommand.companion(sourceDir)`, copies it to the primary clip and opens the engineering
   mode in its own Managed Profile. The command is
   `/system/bin/app_process -cp <apk> /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace --jump-engineermode --open-companion`.
2. The user pastes the command into that managed-profile engineering mode. Its process has uid
   101000 and app ID 1000; with `--jump-engineermode` it opens
   `com.sprd.engineermode/.EngineerModeActivity` in user 0 through
   `IActivityManager.startActivityAsUser` and exits 0 without taking the lock, creating a bridge or
   changing state. The clipboard is shared with related profiles, so the main user sees the same
   content unless a cross-profile clipboard restriction is set.
3. The user pastes the same command into the main-user engineering mode. That process has uid 1000,
   where `--jump-engineermode` has no effect; `--replace` takes the instance from any live holder
   and the new daemon starts with the Main and Companion bridges. Once the instance is serving
   and the bridges have started, `--open-companion` launches Companion in its managed profile.

The engineering-mode page execs the command's whitespace-separated argv literally, so the APK path
must contain no whitespace. No script file is written for the daemon launch. The installer submits
the installed APK's `DaemonMain --replace` command directly and waits for the daemon PID set to be
replaced. Both paths explicitly displace a stale daemon so its replacement exposes the independent
Companion bridge; no version comparison is part of the decision.

### Action Key

After taking the instance lock, [`ActionKey`](../daemon/src/main/kotlin/app/tekit/daemon/ActionKey.kt)
looks up the `KEY_F5` capability in `/proc/bus/input/devices` and opens the matching event nodes
read-only and without grabbing them. A discovery, open or read failure closes the evdev source,
discards its pending gesture and logs the reason before starting the fallback.

The fallback sets `log.tag.InputReader=VERBOSE` and reads a dedicated `logcat -v uid` stream. It consumes fresh
`D` and `V` level `InputReader: processEventsLocked` records whose log UID is 1000, for raw
`type=1 code=63` in the main and system buffers. It ignores key repeat and discards incomplete
gestures when the stream ends or delivers stale events. The listener uses its own filters and
leaves the log buffers and the App's log pipes intact. On orderly exit, it restores the property
if it changed the value and the property still reads `VERBOSE`.

Short presses last less than 5 seconds. The daemon groups presses from the same device when at
most 250 ms separate a release from the next press, then acts after a 250 ms quiet window. In
`HYDRATED`, a single short press toggles Dock. The App closes a resumed Dock on its main thread,
and the daemon opens Dock when the App has no resumed Dock. Exactly three short presses request
dehydrate in `HYDRATED` or schedule the daemon-owned hydrate conversion in `NOT_HYDRATED`. A single
hold of at least 15 seconds in `HYDRATED` requests teardown on release when the App's Maintenance
setting allows Action Key uninstall. The setting defaults to off. `APP_READY` ignores all gestures.
The daemon asks the attached Main App to run dehydrate and teardown with the App-owned package plan.
The daemon attempts to show “脱水” when dehydrate starts, “复水” when an Action Key hydrate is
scheduled, and “移除” when an Action Key teardown starts.

Teardown keeps its own uninstall plan and self-uninstall path. It shares the system-association,
MDM-policy and VPN restore primitives with dehydrate; dehydrate has no uninstall step.

## App state and daemon statelessness

`app-state.json` version 6 is the App-owned product state record
([`AppState`](../app/src/main/kotlin/app/tekit/state/AppState.kt),
[`AppStateCodec`](../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt),
[`AppStateStore`](../app/src/main/kotlin/app/tekit/state/AppStateStore.kt)). It lives in
device-protected `files/app-state.json`, because the daemon and the VPN must work before the first
unlock. Only the main App process writes it: `TekitApplication` returns early for any other process
name, otherwise constructs one `ProductRuntime` with one store. Writes are `tmp -> fsync -> atomic
rename` under a store lock; the runtime publishes an immutable `Snapshot` after each write.

The record carries `notHydrated`. The schema is in
[contracts.md](contracts.md#state-file-app-statejson-version-6); the upgrade map is in the codec.
The App also owns the log buffer at shared `/sdcard/tekit/logbuffer`, the mihomo home in
device-protected `files/mihomo/`, and the dock history in credential-encrypted storage.
The App caches installed base APK digests in per-user device-protected preferences. Bridge attach,
catalogue restore and update recovery share the cache. Each entry describes one installed APK and
is validated against PackageManager and the APK file. Confirmed updates refresh the entry from the
installed package.
[`DisplayOperations`](../app/src/main/kotlin/app/tekit/runtime/DisplayOperations.kt) owns the App's
density trial and persists it under `display` before sending the requested density. Confirm and
cancel use the daemon that opened the trial. Startup and daemon attach reconcile an orphaned
record, and opening another trial requires a settled record. The daemon owns the live ten-second
rollback timer.

The daemon persists no state file. It keeps in-memory state: the attached
[`AppSession`](../daemon/src/main/kotlin/app/tekit/daemon/AppSession.kt) with the App's APK identity
and the five service binders from the bridge reply, the `selfRegistered` flag,
the last self `APP_INFO` row, the measured `displayBaseline` (`Int?`), the `lastError` and
the restart schedule in
[`DaemonRuntime`](../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt); the last
`DevicePolicy` in `DevicePolicyReconciler`; the display trial timer in `DisplayDensity`; and open log streams.
The hydration state (`HYDRATED`, `APP_READY`, `NOT_HYDRATED`) is an in-memory value owned by
[`Hydration`](../daemon/src/main/kotlin/app/tekit/daemon/Hydration.kt), not part of `DaemonState`,
`HelloResult` or the App state. The daemon also retains the last package binder for a later
daemon-led hydrate.

The App's `app-state.json` and the installed packages supply the owned rows. A daemon classifies
its hydration state from Main's attach reply, or from Companion's read of Main's visibility in
user 0 before Main attaches; until either answer arrives it reports `APP_READY` provisionally.

## Startup and activation

[`RuntimeService`](../app/src/main/kotlin/app/tekit/RuntimeService.kt) gives Main foreground-service
priority while the App runs in the background independently of the VPN. It publishes an ongoing
notification that opens Settings. The boot receiver requests it on `BOOT_COMPLETED` and
`MY_PACKAGE_REPLACED`; a resumed Main Activity can also start it. Android can recreate the started
service after reclaiming the process. A new `TekitApplication` loads durable App state and
initializes a new `ProductRuntime`.

The daemon checks Main's `RuntimeService` every five seconds while Main is visible in `APP_READY`
or `HYDRATED` and dehydrate is idle. It requests a foreground start when the service is missing or
has not entered the foreground. On Android 9, `ProductRuntime` also
ensures the service after a background attach or hydration completion. The service accepts repeated
start requests and creates its foreground notification on the first successful start.

### Interactive operations

`ProductRuntime` owns the process scope for console operations. Controllers in that scope own
APK staging and confirmed installs, managed package changes, teardown, self-update and its volume
requests, density trials, the manual uninstall queue, and Mihomo file mutations. The foreground
service provides the Android component lifetime. Activities submit actions, observe operations, and
present user prompts. Settings can answer an outstanding update volume request or resume a manual
uninstall step. A density trial keeps its deadline across windows. Install claims, self-update
records, and the density trial record support reconciliation after process death.

[`SelfUpdateOperations`](../app/src/main/kotlin/app/tekit/update/SelfUpdateOperations.kt) owns
the update request, volume prompt, status message, and settlement deadline. Recovery reads and
settles the durable update record under the same package lock as installation and suspension.

[`InstallOperations`](../app/src/main/kotlin/app/tekit/install/InstallOperations.kt) owns managed
package requests and results. [`PackageMaintenance`](../app/src/main/kotlin/app/tekit/maintenance/PackageMaintenance.kt)
owns catalogue review and executes teardown from both the console and the Action Key. The
handshake calls [`CatalogueReconciliation`](../app/src/main/kotlin/app/tekit/catalog/CatalogueReconciliation.kt)
to settle claims and reconcile the attached daemon's catalogue under the package lock.

### Background startup

`TekitApplication.onCreate` loads the state off the main thread,
registers the daemon listener, settles an interrupted update and opens log storage after the first
unlock. When the record has `notHydrated = true`, the runtime starts the read-only hydration
observer. Normal handshake, activation, VPN, Dock, install, and log collection are suspended. The
[`BootReceiver`](../app/src/main/kotlin/app/tekit/BootReceiver.kt) starts the process after
`BOOT_COMPLETED` and re-arms the idempotent startup tracks unless the App is not hydrated.
`UnlockState` gates both background
tracks on the first `ACTION_USER_UNLOCKED`; activation also needs the lock screen dismissed.

[`StartupCoordinator`](../app/src/main/kotlin/app/tekit/StartupCoordinator.kt) watches the VPN every
5 s after unlock and starts it when consent is held and the profile is valid; a
failed start backs off up to 60 s. Only the Network page's master switch clears the intent; a system
or another-app revocation is reported and the watch keeps retrying while the ensurer maintains the
VPN gates.

Daemon activation ([`ActivationController`](../app/src/main/kotlin/app/tekit/ActivationController.kt),
[`TekitAccessibilityService`](../app/src/main/kotlin/app/tekit/TekitAccessibilityService.kt)):

1. A request is admitted only when credential storage is unlocked and the lock screen is dismissed:
   the run drives the screen. A user request on a locked device is refused with a message.
2. A user request waits up to 2 s for the daemon's own bridge attach loop, or up to 60 s once its
   attach call has begun. A running daemon attaches without any accessibility window.
3. With no daemon, the accessibility service covers the screen with a white overlay, opens
   `com.sprd.engineermode/.EngineerModeActivity`, and drives `DEBUG&LOG -> Adb shell`.
4. It builds the `app_process` command with `DaemonCommand.main(sourceDir)` —
   `/system/bin/app_process -cp <sourceDir> /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain`
   — and enters it directly into the Adb shell page; when the page still shows the previous
   command, the automator clicks `END` once, enters the text, clicks `start_btn1` once and presses
   Home. The page execs the whitespace-separated argv without a shell, so every token is literal
   and the APK path must contain no whitespace. No script file is written for the daemon launch.
   The `END` click only returns the page to a state that accepts a new command: it sends no signal
   and does not stop the previous process. The engineering-mode page is only a launcher, not a
   result channel.
5. A daemon attach while the bridge runs is the success signal. The overlay is removed only after
   the active window is no longer `com.sprd.engineermode`, so Home has taken effect; a 5 s fallback
   presses Home again and removes it. Ten taps on the overlay and the system's interrupt path are
   the manual escape. The run times out after 60 s.

The Engineering Mode task stays in Android Recents. The Dock filters Engineering Mode by package.

The automatic activation has one rule and makes one attempt per period. A period starts with a system
boot or a package replacement, so a self update and a boot install start a new one. The attempt runs
when all of these hold:

- `autoActivation` is on, the accessibility service is connected, the lock screen is dismissed and
  the App is hydrated;
- no daemon exists: for 3 s on end, none attaches and a connect to the instance lock is refused. A
  denied connect means that a daemon holds the lock, because SELinux checks the peer only after the
  kernel has found it. The App sends nothing over that socket;
- [`ActivationAttempts`](../app/src/main/kotlin/app/tekit/ActivationAttempts.kt) has no mark for the
  period. Every started activation, automatic or requested, sets it, and so do stopping the daemon
  and the teardown. A failed, stopped or crashed daemon is then started again only by the user.

The mark is the boot count and the package's update time in the device-protected `activation`
preferences. The rule is evaluated after the unlock at process start, on `BOOT_COMPLETED`,
`ACTION_USER_PRESENT`, the console's resume in `SettingsActivity`, when the accessibility service connects and when the
daemon dies.

On a first install, `SettingsActivity.onCreate` reads `Endpoints.EXTRA_INSTALLER_APP_CONFIG` — the
Base64 payload the bootstrap passed with `am start` — and calls
`ProductRuntime.applyInstallerConfig`. The config is decoded strictly as `AppConfig` and applied
only when `app-state.json` did not exist when the process started, at most once per process; an
existing record is never overwritten and a bad payload is logged and ignored.

## Install, uninstall, self update, teardown

### Managed package install

[`InstallActivity`](../app/src/main/kotlin/app/tekit/InstallActivity.kt) opens every managed install:
the App's file picker starts it, and other apps reach it through its `VIEW` filters. It is exported,
so it opens a review first. The App commits the install after the user confirms the package and
split selection. The process-owned install session keeps the files until the confirmed job ends.
A failed install can be retried from an attached card.

[`InstallPackages`](../app/src/main/kotlin/app/tekit/install/InstallPackage.kt) prepares the file in
`cache/install/<uuid>/`. The format is recognised from the content: a zip with `AndroidManifest.xml`
at its root is an APK, a zip with APK entries is a bundle (APKS from SAI or bundletool, APKM, XAPK).
An encrypted APKM is not a zip and is refused. A split is identified by the `package` and `split`
attributes of its binary manifest ([`ApkManifest`](../app/src/main/kotlin/app/tekit/install/ApkManifest.kt)),
not by its file name. A bundle without a supported ABI, with several bases or with several packages
is refused.

[`SplitSelection`](../app/src/main/kotlin/app/tekit/install/SplitSelection.kt) sorts the splits into features,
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
but can be installed. The session retains all splits during review, execution, and retries from an
attached card.

The base is read with the App's `PackageManager` and must not be `app.tekit`; it must have a
positive version and a signing certificate. Directories a killed process left behind are deleted after
24 hours.

[`ManagedApps.install`](../app/src/main/kotlin/app/tekit/install/ManagedApps.kt) builds an `MdmRow` from the
base APK (`appId=0`, label as name, empty download URL, type 0, rating 0). Before the call it persists
the package into `mdmScope`, writes an `InstallClaim` and adds the package to `PendingInstalls`; the
VPN snapshot is refreshed so the rewriter hides it.

`mdm.rowWrite` carries the `MdmRow`; `mdm.install` carries 1–64 read descriptors and only the target
package name, version, size and timeout, never the row itself. The App writes the row first. The
daemon then checks that the row exists with the requested version, adds the package to the install
whitelist, refreshes mdmservice through `IActivityManager.killUid`, then runs one PackageInstaller
session owned by uid 1000 with installer `com.android.packageinstaller`: `base.apk`, `splitN.apk`,
`fsync`, commit, wait for the local `IIntentSender` success result, and confirm that PackageManager
reports at least the target version. If it reports the installed package only in a lookup that includes hidden
packages, the daemon verifies the target version for user 0, restores visibility and confirms the
visible version. It returns the version PackageManager actually reports; when that differs from the
requested row, the App writes the corrected row with `mdm.rowWrite`. The App's RPC deadline is the
daemon timeout (300 s default) plus 30 s.

If a newly created install session cannot be opened or wrapped, the daemon abandons it by ID. A
failure during abandonment is attached to the original error.

After staging the APKs, both install paths temporarily remove the target from
`persistent_app_white_list`. The installed APK is shared across users, so the daemon checks for
persistent processes of the target package in each user, including Companion during self-update.
It calls `killUid` for each affected UID that belongs solely to the target app and confirms that
the processes are ordinary or gone before committing. Policy reconciliation skips the target until
the session settles. The daemon restores the previous entry on success or failure after the
session finishes or is abandoned. Android applies the restored entry when it creates a process
record for the updated app.

The claim must be durable before the App sends the request. An open claim for the same package is
settled against PackageManager before another install can claim it. After the daemon confirms the
install, the App persists `managedApps` and clears the claim in one state write, then writes the
bundle's `.obb` entries to `Android/obb/<package>`. A state write failure preserves the claim. An
OBB failure reports an installed package with incomplete data. A definite failure before the APK
install drops the claim and keeps `mdmScope`. An uncertain result or an invalid install reply keeps
the claim for reconcile.

`mdm.uninstall` removes the package and its install-whitelist entry; `mdm.rowDelete` deletes the
catalogue row and refreshes mdmservice. [`ManagedApps.uninstall`](../app/src/main/kotlin/app/tekit/install/ManagedApps.kt) calls them in
that order and clears `managedApps`, `mdmScope` and `installClaims` only after both succeed. An
already absent package is success. `app.tekit` is rejected by both: self removal belongs to self
update and teardown.

### System-app store

The `系统应用` tab reads the catalogue with `mdm.apps`: the daemon folds `APP_INFO` to one row per
package, pairs each row with the installed version PackageManager reports and skips `app.tekit`.
[`SystemApps`](../app/src/main/kotlin/app/tekit/catalog/SystemApps.kt) excludes packages in
`managedApps`, `mdmScope` and `blockedSystemApps`.

A system-app install downloads `DOWNLOAD_URL` through
[`ApiClient`](../app/src/main/kotlin/app/tekit/network/ApiClient.kt), verifies size/md5 and the APK's package,
version and signer, then writes the row with `mdm.rowWrite` and installs with `mdm.install`. It does
not write `managedApps`, `mdmScope`, `installClaims`, `alwaysRunApps` or `PendingInstalls`, so the
package stays out of tekit's management and hidden-app sets. A system-app uninstall calls only
`mdm.uninstall`; the catalogue row stays, the list then shows the app as not installed and it can be
installed again. Catalogue rows are the store, not installation records.

`屏蔽` and manual package entry in the System Apps toolbar both save the package to
`blockedSystemApps`, delete its `APP_INFO` row with `mdm.rowDelete`, and uninstall it for the
owner user with `mdm.uninstall`. Each cleanup operation can complete independently. The
App retains the entry if cleanup fails and retries cleanup when applying an OEM catalogue
update. The blocklist covers system-app store packages, with Tekit-owned packages and the
OEM catalogue and login services protected. Removing an entry clears any stale catalogue row
and makes the package eligible for the next `更新应用列表`. Installation uses the restored row.

### Self update

Self update accepts only the composite release package.
[`UpdatePackage`](../app/src/main/kotlin/app/tekit/update/UpdatePackage.kt) accepts the whole
`tekit-<versionName>-<versionCode>.tar.zst` or its volumes (`*.tar.zst.00`, `.01`, ...). The first
selection must be the whole archive or `.00`; when the zstd stream crosses a volume boundary the
App asks the user to pick volume 2, 3, ... and reads only that file. `VolumeInputStream` joins the
selected volumes and the decoder streams `tekit/update/tekit.apk` through a reliable pipe.
The reader checks tar entry paths and caps the APK at 512 MiB.

`update.stage` writes the stream into an Android install session. From the session's read descriptor
the daemon verifies `app.tekit`, a version at least as recent as the installed one, and an exact
match of the installed signer set. It returns the verified version and digest. The App persists
`update = INSTALLING` with that identity and sends `update.commit` for the same token. The daemon
checks the installed package again, writes the target OEM row using the existing disguise, and
commits through the shared installer (600 s daemon timeout). The daemon can finish after Main
exits. It follows the installed package version and schedules a restart from its `sourceDir`.
An unused staged session expires after one minute and Main can cancel it with `update.cancel`.
If a commit fails, the daemon reconciles the OEM row with the installed APK once the outcome settles.

The `update.install` compatibility RPC accepts the APK descriptor and App-written target row from
older Main builds. Main's update owner cleans abandoned APKs in `cache/self-update` from those
builds.

The App settles `INSTALLING` from the installed version and checks the APK digest when the
installed version equals the target. It keeps an unconfirmed install open for 660 s. A later
matching install updates `FAILED` to `COMPLETE`.

### Teardown

`teardown.execute` runs the App's plan under the exclusive gate in this order:

1. `uninstall_apps`: uninstall `managedApps`; an absent package counts as success.
2. `mdm_rows`: delete catalogue rows of `managedApps + mdmPackages`.
3. `mdm_policy`: remove tekit's USB/Bluetooth helper rows and the install-whitelist entries of the
   teardown packages (`managedApps`, `mdmPackages` and `app.tekit`), then refresh the catalogue.
4. `system`: remove tekit's accessibility component, clear always-on VPN/lockdown only when still
   tekit's, remove the VPN icon, clear tekit's assistant, restore DocumentsUI and the VPN confirm
   dialog, remove tekit, the engineering mode and the always-run entries from the persistent-app list, restore the VPN AppOps, and
   cancel an open density trial.
5. `uninstall_self`: when this step is selected and every executed step succeeded, resolve the one
   named managed Companion profile, remove it through uid 1000's user manager, then remove tekit's
   row and wait for the Main self-uninstall. A profile lookup failure, other cleanup
   failure or failed profile removal keeps tekit registered and Main installed. A failed uninstall
   reply is checked against PackageManager before the daemon reports the result.

A cleanup failure returns the per-step failures, re-asserts tekit's registration and resumes
policy reconciliation. An unconfirmed self-uninstall reports the uninstall and any verification or registration
failures before the daemon exits. The App reports a lost RPC result as awaiting confirmation.
The compatibility method `teardown` acknowledges scheduled self-removal about one second before
the daemon attempts it.

Without a daemon, the App still opens the same plan: the daemon steps are shown greyed with `Daemon
未连接`, and the available path asks the system uninstaller for each managed package. It keeps
tekit and Companion installed because the system uninstaller cannot remove their Managed Profile.
This partial uninstall cannot restore system settings or MDM state, and the plan says so. The
system and MDM-policy steps use the same `SystemAssociationRestore`, `MdmPolicyCleanup`
and `VpnSettings` primitives as dehydrate. Teardown also uninstalls packages.

## Device policy reconciliation

Main supplies desired state at handshake and after changes. The daemon's
[`DevicePolicyReconciler`](../daemon/src/main/kotlin/app/tekit/daemon/policy/DevicePolicyReconciler.kt)
invokes the resource handlers on policy updates, on `system.repair` and every 10 s while
`HYDRATED`. A periodic pass takes the same lifecycle write permit as a mutating RPC and retries
when another operation holds it. Main attachment and policy changes share the device policy lock.
Each policy call checks the authenticated Main session under that lock before writing.

The daemon caches the policy in `APP_READY` and starts reconciliation at hydration completion.
During the conversion, hydration reconciles the VPN gates directly after unhiding Main. An attach
that declares `notHydrated=true` while `HYDRATED` clears the cached policy before publishing
`APP_READY`. Dehydrate and teardown take the exclusive permit before pausing reconciliation
and releasing system associations. A failed teardown resumes reconciliation with the cached policy.

Resource handlers:

| Resource | Write |
| --- | --- |
| Accessibility | add tekit's component, `accessibility_enabled=1` |
| VPN | ensure the App and mdmservice AppOps, consent component, status-bar icon, always-on package and lockdown |
| Assistant | `assistant=app.tekit/app.tekit.DockActivity` |
| USB debugging | reconcile helper row `{3:1,19:1}` and verify `adb_enabled` |
| Bluetooth | helper row `{2:1}` |
| DocumentsUI | enable/restore `com.android.documentsui` |
| Persistent apps | keep `app.tekit` and `com.sprd.engineermode`, and apply each managed app's always-run setting |
| SPRD startup | add missing Main allowlist rules when the vendor service is reachable |

The persistent-app setting uses Main's managed package list as its write scope. The daemon removes
disabled entries within that scope and adds enabled, installed packages. Other packages keep their
current membership. An active APK replacement defers adding that package and honors an explicit
removal before the install session closes. Managed uninstalls, dehydrate and teardown release the
corresponding persistent entries.

[`UsbDebugging`](../daemon/src/main/kotlin/app/tekit/daemon/system/UsbDebugging.kt) applies the MDM
helper rule before writing the Android ADB setting. A setting that fails read-back is reported for
retry on the next pass. Pausing or removing Tekit releases its helper row to OEM policy.

When Main enables OEM component cleanup, `LauncherCleanup` monitors Home while hydrated on tablets with
`com.android.iflylauncher3` installed. Visible tasks and usage events reset the 60-second timer
on a Home visit. At expiry, it checks visibility again and force-stops
`com.android.iflylauncher3` and `com.iflytek.iflylogin` for user 0 once per period away from Home.
A visible login activity defers cleanup. Disabling the setting or pausing reconciliation cancels the timer.

[`VpnSettings`](../daemon/src/main/kotlin/app/tekit/daemon/system/VpnSettings.kt) reconciles the same
VPN gates during device policy passes and after Main becomes visible in hydration. Dehydrate and teardown
release Tekit's always-on binding, lockdown, consent component and icon setting. Teardown also
restores the App and mdmservice VPN AppOps. `system.permissions` reports accessibility, the VPN
AppOp, always-on VPN and lockdown.

## MDM catalogue and application list

The catalogue is the OEM `APP_INFO` table behind `AppInfoProvider`
([`MdmCatalog`](../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt)). Writes use the
provider's camelCase keys, reads/selects use uppercase columns; a row is updated in place and
inserted only when absent. `insert`'s URI is ignored. Every write is one provider call; a batch is
not a transaction. `mdm.rowWrite` only upserts; `mdm.rowDelete` refreshes when it removed rows, and
`mdm.ownedWrite` refreshes when its caller asks, as do `mdm.install`, self-update commits,
`mdm.appListApply` and teardown. Refreshing kills every process of mdmservice's UID through
`IActivityManager.killUid`; the call returns after the kill request, and an uninstalled mdmservice
is a no-op. The provider remains authoritative for catalogue reads.

`app.tekit` and every managed/scope package are the same kind of owner on the App side
([`OwnedApps`](../app/src/main/kotlin/app/tekit/catalog/OwnedApps.kt)). Each owner has a base row (self from
the installed APK and fixed self metadata, managed apps from their APK) plus a stable disguise
target package in `app-state.json`. `NAME`/`ICON` are cached when that target is selected and are
not refreshed afterwards. The App sends rows through `mdm.ownedWrite`; `TYPE` is always `2`. When a
package joins the owner set, rows that used it as their target are rewritten first. A hydration
batch writes every owned row, including Main. Startup writes pending rows and registers Main in
the same batch. The first handshake after hydration can reuse Main's registration on the same daemon.

The daemon exposes the catalogue methods: `mdm.rowWrite` upserts one raw row, `mdm.ownedWrite`
stores the App's already-disguised owned rows and adds their packages to the install whitelist,
`mdm.rowDelete` deletes every row of one package and refreshes mdmservice, and `mdm.apps` returns
the store view (one row per package plus the installed version). None of them installs or
uninstalls a package.

MDM ignores hidden packages, so dehydrate deletes only the catalogue rows of the packages it hid;
a hidden package stays installed, and a package that remained visible keeps its row. The App
rebuilds its owned rows from its own state and the installed packages before it asks the daemon to
unhide the managed packages; `mdm.apps` reads the provider only, in every hydration state.

On every App handshake, `mdm.reconcile` receives the App's `scope` and `managed` sets. The daemon
deletes rows that are inside `scope`, not managed and not tekit; a managed package with no row is
returned in `missing`. The App settles claims first (installed
version at or above target joins `managedApps`; missing/old claims remain until the 10 min TTL; an
unreadable package state keeps the claim), then collapses `mdmScope` to `managedApps + open
claims`. After that the App syncs its owner rows. The explicit application-list update reviews the
full catalogue.

The App-side application list
([`AppListSync`](../app/src/main/kotlin/app/tekit/catalog/AppListSync.kt),
[`MdmApi`](../app/src/main/kotlin/app/tekit/network/MdmApi.kt),
[`ApiClient`](../app/src/main/kotlin/app/tekit/network/ApiClient.kt),
[`AppListDecoder`](../app/src/main/kotlin/app/tekit/catalog/AppListDecoder.kt)) reads the OEM login via
`ifly.login`, builds the signed V7 form request, and sends it through
[`BootNetworkRelay`](../app/src/main/kotlin/app/tekit/network/BootNetworkRelay.kt) when the boot network is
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
at most 32 MiB and its decoded body at most 16 MiB. Both upload one gzip payload as
`mdm.appListPlan`, then re-upload the same list for `mdm.appListApply`. Plan is read-only and computed
against the current catalogue; apply recomputes it and executes only the selected
`(package, change)` keys.

The payload carries `dataList` and `keepPackages`. The App filters `blockedSystemApps` out of
`dataList` and puts their package names in `keepPackages` along with
`managedApps + mdmScope + installClaims`. `keepPackages` rows and `app.tekit` are outside the plan.
Every other current row absent from `dataList` is a `DELETE` candidate, including OEM rows: the update list is
the catalogue sync, and the review decides which deletions are applied. The `Apps` page's system tab
is the UI for this flow and for the catalogue rows themselves.

## VPN, rewriter and proxy

### VPN

[`TekitVpnService`](../vpn/src/main/kotlin/app/tekit/vpn/TekitVpnService.kt) is the `VpnService`
and all TLS/rewrite work runs in the App process. `VpnController` is the single control and state
entry: `Stopped`, `Starting`, `Running(controller, secret, rewriterPort)`, `Failed(message)`, plus
`KernelReloadState`. `start`, `stop` and `reload` are serialized on one worker thread.

On start the service declines before user unlock, enters the foreground, requires the App's
published `VpnConfig`, requires the compiled rewriter certificate, prepares `files/mihomo/` and
reads `profile.yaml` (the built-in default when absent), installs the metacubexd assets, starts
`RewriterServer` in CONNECT mode, establishes the TUN and starts mihomo. The TUN is:

- IPv4 `172.19.0.1/30`, IPv6 `fdfe:dcba:9876::1/126`, MTU 9000, DNS `172.19.0.2`;
- routes `0.0.0.0/0` and `::/0`, non-blocking, unmetered on Android 10+;
- every app captured except `app.tekit`, so the App's own sockets do not loop back.

The controller is `127.0.0.1:9097` with a random 16-byte hex secret. mihomo serves the dashboard at
`/ui`; the App opens `http://127.0.0.1:9097/ui/#/setup?hostname=127.0.0.1&port=9097&secret=…` in a
GeckoView session.

The mihomo kernel (`:proxy`) merges the user's profile
([`profile.go`](../proxy/src/main/go/profile.go)): it removes `tun`, all inbound ports, `listeners`,
`secret`, `interface-name`, `routing-mark`, `external-controller*` and `external-ui*`; sets a gvisor
TUN on the detached fd, MTU 9000, `dns-hijack: any:53`, TLS/HTTP sniffing, fake-ip DNS when absent;
forces `external-controller`, `secret` and `external-ui`; appends an HTTP proxy `tekit-rewriter` at
the rewriter port; and prepends one rule per rewriter host pattern, targeting `tekit-rewriter`.
`find-process-mode: off` is set when process lookup is disabled.

### Tailscale outbound

A `type: tailscale` proxy can set `derp-dialer-proxy` to the name of a mihomo proxy or proxy
group. Tailscale opens local UDP sockets for STUN and peer discovery, and uses DERP as the relay
fallback. TCP connections and HTTPS latency probes to DERP use the selected chain. Tailscale can
use DERP while discovering a direct path and switches peer traffic to direct UDP when that path
becomes usable. The chain must be able to reach DERP independently of that Tailscale outbound.
`coord-dialer-proxy` selects a mihomo proxy or proxy group for coordination server HTTPS and Noise
connections. `control-url` selects the coordination server address. `dialer-proxy` supplies the
system dialer and is the default for coordination and DERP when their dedicated fields are absent.
Configuring either dedicated dialer opens local UDP sockets for STUN and peer discovery.

Mihomo reports interactive login URLs through JNI. `VpnController` keeps pending requests for
running outbound instances in memory. Settings displays the proxy name and URL with actions to
open or copy the link. While Settings is closed, a notification opens Settings when notifications
are allowed. Authorization, removal of the outbound, and VPN shutdown clear the corresponding
prompt.

The Gradle task `:proxy:prepareMihomoForks` copies the versions pinned in `go.mod`, applies the
[fork patches](../proxy/src/main/go/forks), and creates the Go module file used to build both JNI
libraries. The build uses Git to apply the patches.

### VPN profile reload

A reload re-reads the profile and applies it with the same TUN fd, controller, secret and rewriter
port. If the apply fails and the native listener still owns the TUN fd, the VPN stays running and
the reload reports the error. If the TUN is lost, the service releases its resources and publishes
`VpnState.Failed`. The startup coordinator can retry when the current profile and consent are ready.

### VPN startup and status

The daemon maintains the VPN settings while tekit is active. Main starts the VPN when the
profile and system permissions are ready. Runtime Status shows the connection state and
permission gates, and offers a retry when the service is stopped or failed.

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
- telemetry uploads (three `api.changyan.com` paths: `/mdm/dev/insertViolationRecord`,
  `/mdm/uploadViolationV4` and `/tablet/v2/device/metricReport`; plus
  `dcp.changyan.com/dcp-upload/upload` and `csmp.changyan.cn/admin/v3/log/upload`) answered with
  an OK body while `blockTelemetry` is on;
- `/mdm/dev/queryApplicationByConditionV7` always 403;
- `/mdm/loginWayV3` rewritten to set `data.isMessageLogin=1`, adding the field or a missing/null
  `data` object; the other response conditions match the rules reference;
- `getHidingApps` on `api.changyan.com` (`/mdm/getHidingApps`) and `xktptapi.changyan.com`
  (`/mdm/getHidingApps` and `/smdm/getHidingApps`) rewritten to the highest `level` group with
  `hidingFlag=1`, including tekit and every managed/pending package;
- everything else passes through.

The five local-policy switches (`LocalPolicy` page) and the telemetry/process-lookup switches (`Network`
page) are in `AppConfig`. `VpnConfigMapping` publishes them into the VPN snapshot; the rewriter reads a fresh
snapshot per request, so only `findProcess` needs a kernel reload.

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
[`setProductContent`](../app/src/main/kotlin/app/tekit/ProductActivityContent.kt) gates Settings,
Dock, and Install on the loaded hydration state. While suspended, these Activities finish.

Destinations:

- `Overview`: one state card with the first open issue (daemon, VPN, permissions, accessibility
  service) and its action, an entry to `Guide`, the entry to `Status` while an issue is open, and
  the last errors when there are any. The console opens `Guide` on the first foreground visit for
  a newer app version code and records the displayed version in Main's local preferences;
- `Apps`: two mutually exclusive chip tabs. `我的应用` is the managed package list with the per-app
  always-run choice, APK install and uninstall. `系统应用` lists the `APP_INFO` catalogue rows that
  are available in the system-app store, with install status and actions to install, update,
  uninstall or block each package. `更新应用列表` fetches and reviews the OEM catalogue changes.
  The toolbar's `管理黑名单` action lists blocked package names and supports manual entry and removal.
- `Network`: dashboard, config editor, process lookup, kernel reload, telemetry blocking,
  local policy, controller and secret while running;
- `Device`: USB/DocumentsUI/Bluetooth policy, local admin, density control with a 10 s confirm
  dialog. The App persists the preview record and supplies it as the display recovery plan. The
  daemon owns the preview timer, the WindowManager check and the recovery write. Closing an
  Activity schedules recovery for the preview record that Activity owns;
- `Maintenance`: entries to `Status` and the log pages, self update, and a `停用` section with
  `暂停 tekit` and `卸载 tekit`. The uninstall plan lists every step with its availability.
  When the daemon is disconnected, the dialog offers manual uninstall for managed apps and marks
  the steps that require a daemon as unavailable. A failed full teardown opens a dialog with the
  failed steps.

Routes:

- `Status`: daemon activation (button, auto activation, accessibility service),
  the VPN state and retry action, the four permission gates and their repair, SPRD startup policy
  and its system Settings guide on the Android 9 CB-C8-STU, session facts, and stop. The daemon
  reads Main's three allowlist entries when `power_ex` is reachable and fills missing entries
  during device policy reconciliation and `system.repair`. The App refreshes the read while it is in the foreground.
  A confirmed missing entry appears as an Overview issue. An unavailable read leaves the
  Overview verdict to the other health checks;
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

The App's package label is `AAA_core`; its Activities carry tekit labels. There is no launcher icon:
`DockActivity` is an exported explicit entry and shows the dock over the current app; the daemon also registers it as
`Settings.Secure.assistant`, so a long-press Home opens it. `SettingsActivity` is the console; the
bootstrap starts it with the installer appConfig, and the dock opens it as tekit's console.
`CompanionActivity` is the exported recovery entry in the Managed Profile. Dock hides its own
activities and `InstallActivity` from cards and foreground history. The vendor engineering mode
(`com.sprd.engineermode`) gets no card from a task or from the use history and no all-apps entry. A second ASSIST while the dock is
resumed leaves the board as it is; only a window that comes back from covered starts a new opening. The dock reads recents
through `tasks.recent` (at most 32), folds foreground switches from `usage.foreground` into its
history, and holds pins/frecency in credential-encrypted history storage. A task thumbnail comes
from `openTaskSnapshot`: the daemon calls `getTaskSnapshot` (Android 9 `activity`, 10+ the
App-supplied `activity_task`), reads the snapshot's `GraphicBuffer` through `getSnapshot`, wraps it
as a hardware `Bitmap` through the hidden framework factory (`createHardwareBitmap` on 9,
`wrapHardwareBuffer` on 10+), copies it to memory and returns it as JPEG; a missing or failed
snapshot leaves the icon placeholder. The thumbnail decoder trims large black padding with a
clear content boundary from both live snapshots and cached screens. Card screens, their tints,
card icons and their seeds are cached in `files/dock/cache/` and refreshed from the live snapshot
or `PackageManager`; a cache hit is shown at once and a quiet refresh does not rebuild the board.
While `allowBluetooth` is on, the all-apps grid also has a Bluetooth entry that opens the system
Bluetooth settings; it can be searched and pinned like an app and leaves no use record.
Dock launches `com.iflytek.student.hd` through its homework deep link without query parameters.

On Android 9, the task and app menus offer split screen. Dragging an app icon to either side
chooses the first pane. A center drop opens a floating window when Status reports that
floating windows are ready. The daemon places the first split app in the primary split and opens an
edge-to-edge `SplitDockActivity` as the app picker in the other pane. The picker opens on Dock's
recents and also provides All Apps and the Focus prompt. Dock shortcuts keep the visible picker
open. The picker closes when the selected app takes its pane. Back can return the primary app to
full screen. The Android task manager owns the divider and pane sizes. During an active split,
the Action Key uses the focused stack when opening Dock, and the
assistant entry uses the last focused app window's position from the accessibility service.

When Status reports that floating windows are ready, the task and app menus offer floating
launch. Each window hosts a task on its own daemon-owned virtual display. On Android 9, the daemon
initializes the display's parent surfaces at the primary display's extent before setting the floating
size and starting the task. The App's accessibility
overlay displays the live surface above the primary display's apps and forwards touch through
that display's input forwarder. The texture, caption, and frame share a rounded outline.
When the primary app moves into a floating window, a transient backdrop covers the display across
rotation. Dock fades it once the floating surface has a frame and the primary viewport has settled,
with a bounded wait for either.
When a floating launch leaves the primary display on Home, the daemon restores the app that was
behind Dock. If that task is the one moved to the virtual display, the daemon uses the next app
task on the primary display. A launch from Home keeps Home visible.
On Android 9, the physical keyboard overlaps the floating window. Dock clips the covered part of
the host window and pans the content to keep an obscured editor visible. The task keeps its virtual
display size and density. Dock registers the visible host rectangle as a tap exclusion for the
physical display and forwards each touch stream to the virtual display. Dock hides overlays while
it is open or the screen is locked.

Moves and resizes track screen coordinates and update the live overlay during the gesture.
Dock reserves the host bounds during a move and translates the live content, frame and shadow
together. The resting window supplies a touch region for the visible content, caption, and resize
bands. The bands run along the left, right, and bottom edges and both bottom corners, with one
third inside the content and two thirds outside it. The corner targets are wider for diagonal
drags. A touch inside the content starts in the app.
Once movement along a resize axis passes touch slop, Dock cancels the app's touch stream and
resizes from the selected edge. Taps through the surrounding shadow reach the windows below.
A non-touchable frame window supplies the resting shadow when the host cannot set its touch region.
Resizing scales the current frame while dragging. On release, Dock resizes the virtual display
and switches to its new output surface when the first frame arrives. The daemon publishes the
virtual display's logical bounds and projection rotation. The host fits and rotates the texture
into its content area and maps touches to the same logical coordinates. A display with inconsistent
task and projection bounds uses a square output with a proportional viewport.
New windows use the running task's aspect ratio when it matches the Activity's orientation.
A locked Activity defaults to 16:9 in landscape or 9:16 in portrait. An unknown orientation with
no task bounds uses 4:3. The initial window fits within 65% of the work area's width and 70% of
its height. An activity declared non-resizable
keeps its content aspect ratio during a resize by default. Its caption toggle enables free resizing,
and Dock stores that choice per Activity. The host follows the application orientation without
resizing the output again just to transpose the window.

The caption tracks the pointer during a drag. A lateral drag can bring the pointer or the window
against the left or right split target. An upward drag opens fullscreen using the drag distance
and release velocity. A committed drop animates the live surface into its destination.
Minimize detaches the surface and adds the app to a single edge shelf. The shelf starts at the right
edge. The whole group moves together and docks to the nearest side when released. One icon uses its
Material palette and a group of icons shares a neutral surface. Tapping an icon restores the floating task.
Close returns the task to the primary
display in the background and preserves its Recents entry. The fullscreen caption action brings the
task to the foreground.

Returning to fullscreen hides the floating overlay before Android reparents the same task to the
primary display. During a change of orientation, a fitted frame from the floating surface covers
the intermediate layout while the primary display turns. A failed move restores the floating overlay.
A side drop returns the task to the primary display before starting native split. The daemon
keeps the emptied virtual display briefly available while Pie apps apply the migration, then
releases it.

Android 9 bootstrap and permission repair enable `force_resizable_activities`. Status reports
when enabling it requires a reboot. The system teardown step disables forced activity resizing.

In portrait and split panes, recent tasks scroll horizontally in a narrower grid with icon,
medium, and tall tiles. Tall tiles span three icon rows, and available height determines how many
rows fit. Dock stacks tiles upward and adds icon rows until the board fits its width or reaches
the height limit. The edge-to-edge picker anchors the grid above its bottom controls and can use
its entire pane. The standalone compact Dock limits its height to the greater of 40 percent of
the available height or three medium rows
with the controls, up to the available height. The previous task leads the grid. Thumbnail tiles
place the app icon above the title and use a gradient with abbreviated last-use labels. The
primary display's current app icon opens its task menu on tap and shares the tiles' drag gestures.
The rocket closes the tasks shown in the grid. All Apps and the task controls sit below the compact
grid. Labeled cards stack flush, and icons fill the exposed bottom and trailing edges. Columns
follow recency when that layout fits as well as denser packing.
Smaller cards separate neighboring tall tiles in portrait and wide tiles in landscape. An upward
swipe closes a task.

### Digital Wellbeing

Digital Wellbeing runs while Tekit is active. The Main App stores the recurring daily usage
schedule, app selections, focus sessions, and observed foreground use in credential-encrypted
local storage. The dashboard displays app use as time bars by focus intent and use outside a
session. My Apps selects the apps that require a focus session during periods with that rule.

A usage period starts at a local-time boundary and runs up to the next boundary or midnight.
The midnight boundary and strictly ordered start times cover the full day. Slide the timeline
cursor to split a period or select a boundary to merge adjacent periods. A merge keeps the
left period's name and rules. A period can have a
name, a focus requirement, and an auto-pause timeout of 10 to 20 minutes. By default, 00:00–07:20,
12:00–14:30, 17:30–18:30, and 21:30–24:00 use a 15-minute auto-pause timeout. The other periods
require a focus session for reminder apps.

`TekitAccessibilityService` uses activity events to record foreground intervals and visible
window package identities to check the schedule. Visible Dock floating windows count as
foreground and minimized windows are held on the shelf. Auto-pause measures elapsed time
while the screen is off or while no managed app is in the foreground. The timer runs across
consecutive periods that enable auto-pause. It resets during managed foreground use or when
auto-pause is disabled. A screen-off wakeup alarm rechecks eligibility, and the Main App uses
the standard suspension flow. Android alarm delivery can defer a screen-off check.

One elapsed-time lease covers all selected apps. The Dock can start, end, or extend the
session. An extension adds time to the scheduled end of that session. When a period requires
focus, the Dock asks before opening a reminder app and the accessibility service prompts over
a reminder app that reaches the foreground through another entry point. The service shows a
non-interactive countdown in the final three minutes and opens the start dialog when the lease
expires. When the display is off or locked, the dialog opens on unlock. Leaving a prompt for
a guarded app opens Home and minimizes guarded floating windows.

Bootstrap enables the accessibility component at install and the daemon's
`AccessibilitySettings` keeps it in the enabled list. Android surfaces that omit activity
events can affect the granularity of usage intervals.

The Chromium fork can report visible regular-tab time to the Main App through the local
write-only site-usage provider. The dashboard intersects these intervals with measured Chromium
foreground use. A hostname with at least five minutes in the selected range gets its own row
and cached favicon when available. The rest of the measured browser time appears under Chromium.
Clearing Digital Wellbeing history also clears site reports.

### Log collection

Main's process-scoped [`LogRuntime`](../app/src/main/kotlin/app/tekit/logs/LogRuntime.kt) owns the
buffer, capture and views. `ProductRuntime` supplies the persisted capture settings and starts
or suspends log work with the App lifecycle. While enabled, the App holds one
`logcat -b all -v threadtime` pipe from the daemon.
The collector reads the completion frame after draining each pipe. A failed or unresponsive live
stream enters the collector's retry path. A failed finite snapshot is logged and the collector
continues processing the other snapshots and persists the session.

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

For RPC, display and log collection failures, filter the device log by these tags:

```powershell
adb logcat -v threadtime -s tekit-daemon tekit-daemon-service tekit-daemon-display tekit-daemon-logs LogCollector TekitState
```

RPC failures that may have executed include the method, error code and a bounded exception stack
under `tekit-daemon`. These entries omit request data and exception messages.

## Build, test and release

The build prerequisites, the debug build and the JVM test command are in the
[README](../README.md#build-and-test); signing, packaging and uploads are in [release.md](release.md);
the host installer is in [bootstrap.md](bootstrap.md). The product-level facts they share:

- `app/build.gradle.kts` owns the App version; the daemon has no separate version identity. Installer,
  self-update and Companion's engineering-mode command carry the explicit `--replace` flag instead.
- Debug APKs ship only `x86_64`, release APKs only `arm64-v8a`; `:proxy` builds `libmihomo.so` with Go
  and the NDK.
- R8 runs on the release (`isMinifyEnabled = true`); `app/proguard-rules.pro` holds the keep rules,
  keeps the tekit class and member names, and keeps source file and line number attributes for
  retracing with the release mapping file.
- The Android modules have JVM unit tests only (no `androidTest`); the boot host has Node tests.
- `:vpn` compiles `develop/release/cert/iflytek.pem` into `BuildConfig.DEFAULT_REWRITER_PEM` (see
  [Rewriter](#rewriter)), and the composite package `tekit-<versionName>-<versionCode>.tar.zst` carries the same APK under
  `tekit/update/tekit.apk`, which is what [self update](#self-update) reads.
