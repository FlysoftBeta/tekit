# Daemon implementation

`tekit-daemon` runs as Android system UID 1000. Each instance serves one Managed Profile, which hosts Primary, and provides system operations in a fixed Main User scope. Primary owns product state and policy intent. Daemon owns the instance lock, App sessions, and the execution and cleanup of its operations. Companion runs in Main User (Android user 0). [Architecture](../architecture/README.md) · [RPC contracts](protocol.md) · [App sessions and Binder lifetimes](bridge.md)

<a id="进程入口与启动"></a>

## Process startup and target validation

`DaemonMain` requires `Process.myUid()` to equal the exact Android system UID, 1000. It accepts two arguments, an entry mode of `boot` or `daemon` and a canonical ASCII decimal Managed Profile ID in `1..99999`. UID or argument validation failures exit with code 1. The entry point attempts to create a process session, prepares the main Looper if needed, and sets the process name to `tekit-daemon`.

`DaemonRuntime` attempts to detach from the launcher's cgroup and creates the system Context. Before attempting to bind the instance lock or request handoff, it checks both of the following conditions.

- Android lists the target as a Managed Profile of Main User.
- The work profile pointer in `Settings.Global.tekit_managed_profile_user` is readable, contains a canonical ID in the same range, and exactly matches the target.

Bootstrap records the selected profile. Android owns profile membership. [DaemonTarget](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonTarget.kt) reads both at startup, immediately before a takeover request and again under the lock before serving. If either check fails before the yield request, the current holder keeps serving. If the target changes while the successor waits for the lock, the successor exits with code 1 and releases the lock without serving. [Work profile pointer](protocol.md#工作资料指针) · [Bootstrap ownership](bootstrap-helper.md#work-profile-pointer-and-installation) · [System Context primitive](../primitives/09-system-context.md)

The runtime creates its system service wrappers, RPC server, App sessions, lifecycle and exit hooks. Once it holds the lock, it enters `SERVING` and starts accepting lock connections. It handles any required Primary process recovery before starting the Primary connection loop. Opening either App's Provider can start that App's process. [Bridge primitive](../primitives/10-bridge.md)

## Instance lock and handoff

The abstract local socket `app.tekit.daemon` is the shared instance lock. If binding fails, the incoming instance checks whether a holder is reachable by connecting and closing, which is also the App's liveness probe. The holder checks the socket peer's exact UID before accepting a yield request. Only system UID 1000 can request yield. A connection that closes without a request has no effect. The lock is released when the holder exits.

Both entry modes use the same handoff, including when the holder serves the same Managed Profile. Handoff accepts a system UID peer regardless of product version. App attachment independently requires matching product versions and a valid reply for the expected user. [App attachment](bridge.md)

Before requesting yield, the incoming instance offers its Binder to Primary for up to 30 seconds. The announcement returns `ANSWERED`, `PERSISTENT`, or `NO_ANSWER`. All three outcomes allow handoff if the target checks pass. `PERSISTENT` defers recovery of a Primary process using a replaced APK until the incoming instance acquires the lock. Recovery and the update persistence check select the process by name and Managed Profile user ID. Multiple matches or a missing package in the process record prevent the operation. A recovery failure is reported through `system.status.lastError` and the log.

The incoming process sets a 35-second deadline before sending the yield request, then polls for the socket name to become available. The request uses a single unbuffered write because Android 9's local socket flush waits for the peer to read. Binding the lock grants service ownership. If binding or handoff fails, the incoming instance exits with code 1.

For a restart that Daemon starts itself, `Handoff` coordinates one replacement process and concurrent callers share its result. The replacement uses the installed APK from `sourceDir`, takes the target Managed Profile ID, and inherits process output. The holder keeps serving during the wait. Receipt of a yield request completes the holder's wait. If startup fails, the replacement exits before requesting yield, or the 120-second wait expires, the holder records `lastError` and keeps serving. A blank APK path or a stopping instance also fails the restart.

## Lifecycle and dispatch

`Lifecycle` owns the instance state. `DaemonServer` authenticates App callers against the current sessions and takes the exclusive gate for methods listed in `MutatingMethods`. Generic and file calls dispatch through `Handlers` and `FileHandlers`. Typed calls are implemented by `DaemonServer`. Unexpected generic handler failures are reported through `lastError`. [Method catalogue](protocol.md)

[`registerDaemonQueries`](../../daemon/src/main/kotlin/app/tekit/daemon/CoreHandlers.kt) handles the read-only `system.hello` and `system.status` calls. Both read the process identity and current lifecycle state. Status derives `appConnected` and `appUid` from one snapshot of the Primary attachment. `CoreHandlers` registers stop and restart separately.

| State | Behavior |
| --- | --- |
| `STARTING` | Exclusive requests return `UNAVAILABLE`. |
| `SERVING` | An exclusive request can acquire the instance. Re-entering this state through `startServing()` while serving has no effect. |
| `EXCLUSIVE` | The current operation owns the gate. Other exclusive requests wait up to 5 seconds and return `UNAVAILABLE` on timeout. Release returns to `SERVING` if that operation still owns the gate. |
| `STOPPING` | Waiting exclusive calls wake and return `UNAVAILABLE`. New exclusive calls return the same error. |

- `system.restart` runs exclusively and requires an attached Primary with a nonblank `sourceDir`. A missing APK returns `BAD_REQUEST` and a failed handoff returns `INTERNAL`. On success the holder enters `STOPPING` and allows 500 milliseconds for the reply before exiting.
- `scheduleRestartFrom` begins the replacement after a 500-millisecond reply window. Success schedules the holder's exit. Failure keeps the current instance serving.
- `system.stop` records the current boot count through `MainScope` in `Settings.Global.tekit_auto_activation_suppressed_boot`. A missing boot count or write failure is logged. The instance enters `STOPPING` and shuts down after 500 milliseconds. This operation owns the suppression write.

`Lifecycle` owns final cleanup. Stop, confirmed profile deletion and successful restart handoff use `stopAfterReply` to enter `STOPPING` immediately and share a 500-millisecond reply window. An incoming yield request without a pending restart calls `stop()` directly. Both paths run the same hooks once, even when they overlap. Each hook runs in its own thread, with a wait of up to 10 seconds. A timed-out hook is interrupted and logged. The process exits with code 0 after the hooks finish or time out.

Cleanup restores an open display density trial first, while the App sessions can supply a window manager. It then stops the Primary and Companion bridges and the Ensure loop. Each [bridge connection](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeConnection.kt) withdraws its published session and releases its Binder death recipient once. A reply arriving after stop is released without publishing a session. A stopped bridge cannot start another connection loop.

## App sessions and Main User scope

[`DaemonAppSessions`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonAppSessions.kt) owns both App bridges. The Primary bridge opens the Provider in the target Managed Profile and expects a reply from that user. After initializing the Ensure engine, the session owner publishes the session and both users' package and installer services together in one [Primary binding](../../daemon/src/main/kotlin/app/tekit/daemon/PrimaryBinding.kt). It then releases RPCs waiting for the first Primary and starts the Companion connection loop. Detaching Primary withdraws the entire binding.

The `primarySession` supplies the Managed Profile user ID and UsageStats Binder for foreground usage. Display density targets Main User and uses the WindowManager Binder from `companionSession` when available, falling back to `primarySession`.

Package operations capture one binding for installation, removal and readback. A replacement during preparation fails the attachment check with `UNAVAILABLE`. Updating Primary can itself disconnect the session, so confirmation after dispatch reads the installed APK through the captured package service.

Companion checks its local management authority in the Provider in user 0 before accepting its own attachment. A missing owner or inactive admin prevents this attachment. Primary's session stays available independently. When Companion attaches, Daemon requests the Main User display baseline asynchronously. A failed measurement sets `lastError` and leaves the session usable. A later attachment or explicit measurement can retry. [Bridge roles and authentication](bridge.md)

| `MainScope` resource | Lifetime and source |
| --- | --- |
| `settings` | A user 0 `SettingsStore` for the life of the instance. |
| `display` | One `DisplayRouter` serializes measurements and retains the first successful baseline for this Daemon instance. `DisplayDensity` takes the window manager from Companion when attached and otherwise from Primary. |
| `packages` | User 0 package service from the current Primary binding. Unavailable while Primary is detached. |
| `ensureEngine` | Created on the first Primary attach and retained for the life of the instance. |
| Companion presence for permission reads | An attached Companion session establishes presence. Otherwise Daemon checks the Main User package service. An absent package reports accessibility disabled. |
| `mainCompanionInstalled` | A live lookup in the user 0 package service. An absent package or unavailable lookup reads as false. |

## Main User policy reconciliation

Primary sends `DevicePolicy` through `system.policy`. The Ensure engine stores the latest policy in memory. With a recorded policy and an installed Companion, the loop runs immediately and then every 10 seconds. Policy apply, repair, snapshots, and loop passes share `passLock`. Each policy item logs its own failure and the pass continues. Stopping the loop waits for an active pass to finish and retains the policy.

With Companion installed, `system.policy` applies the policy and starts the loop, and `system.repair` applies the current policy and returns a snapshot. When Companion is absent, policy calls only record the policy and repair calls only return a snapshot. `system.permissions` reads the snapshot. All three methods return `UNAVAILABLE` before the engine exists.

The permission snapshot reports whether Android has enabled accessibility and listed tekit's service in Main User (`accessibility`). [`AccessibilityEnsurer`](../../daemon/src/main/kotlin/app/tekit/daemon/ensure/Ensurers.kt) restores a missing entry or disabled switch. If both settings are present, a repair pass leaves them untouched even when the service has disconnected. Companion reports the live binding to Primary over the shared profile connection. [Service status and recovery](ui.md#inspect-status-activate-daemon-or-repair-accessibility)

Each app checks VPN authorization, Always-on VPN and Lockdown in its own Android user. [VPN runtime](vpn-runtime.md) · [Automatic Activation preference](bridge.md#automatic-activation-preference-read)

`DevicePolicy.dockAssistant` requests the Main User `assistant` assignment for Companion's Dock entry. When true, Ensure assigns tekit. When false, Ensure clears tekit's assignment and preserves other Assistant selections. Primary derives the value from Home mode and its confirmed Companion installation record. [Dock entry](ui.md#open-dock-from-assistant)

## Companion setup and recovery

`companion.setup` is a parameterless, exclusive Primary call. Daemon owns the operation and captures its Primary session, Main User package services, installer, and Ensure engine at the start. Missing services or policy return or record `UNAVAILABLE`. Setup pauses Ensure and recovers any pending journal before attempting a new installation or verifying the registration of an existing Companion. An installation uses Primary's installed APK and waits up to 120 seconds.

Setup uses a journal to restore Main User Private DNS and `mdmservice` after temporary changes. When `mdmservice` is present, a recorded UID mismatch or an active Main User Always-on VPN using `mdmservice` blocks the operation with `UNAVAILABLE`. Journal writes and clears have a 2-second readback window. A recovery or clear failure ends the attempt before a new journal can be written.

After installation or registration, Daemon applies the recorded policy. It polls every 200 milliseconds for up to 5 seconds until all of the following hold in the same readback.

- Android reports the expected package version in Main User.
- Accessibility is enabled, and the tekit Assistant assignment matches the recorded policy.
- The published Companion session belongs to `app.tekit` in Main User and matches Primary's APK version code and digest.

Companion checks Main User management authority when it accepts an attachment. Setup can use an existing matching session. A missing session leaves setup unconfirmed. The [c6 service policy](../primitives/12-acl.md) limits Daemon's access to the device policy service. Installing the APK alone does not grant owner authority.

Daemon then verifies the catalogue self row's version and digest. A failed stage skips the remaining stages and returns a `CompanionSetupFailure(error: RpcError)` for each failure. Completed installs and recorded self rows are retained.

Daemon checks the Main User package after installation or registration. If setup fails during that operation or later, Daemon checks the package after cleanup. This covers a catalogue refresh that fails after Android has installed the APK. A positive read sets `installationConfirmed=true` alongside the original failures. An absent package, an unavailable read or a detached Primary leaves installation unconfirmed. Primary uses the observation to choose the recovery action.

Cleanup uses the captured services to restore the resources changed during the attempt and clears the journal after successful restoration. Setup can resume Ensure for an installed Companion and confirm success only while the original Primary binding is current. If Primary disconnects or is replaced, cleanup leaves the live service references under `DaemonRuntime`'s control. A fresh policy from Primary can resume reconciliation.

`Settings.Global.tekit_companion_setup_journal` uses the header `tekit.companion.setup.journal/2` and one `key=value` line per field. The fields are `private_dns_mode`, `private_dns_specifier`, and `mdmservice_uid`. Text uses canonical UTF-8 percent encoding, integers use canonical decimal, and `~` represents null. The reader accepts only the complete version 2 format. An unsupported header or invalid field leaves the journal untouched and returns `INTERNAL` before restoration or installation begins.

[App setup and handshake](app.md#daemon-握手与-companion-设置) · [Package installation and update](installation.md) · [Companion removal and Managed Profile deletion](removal.md)

## Display, tasks, and device operations

- `display.baseline` returns the Main User's recorded density. If the baseline is missing, `measure=true` requests a measurement and `measure=false` returns `NOT_FOUND`. The measurement uses the panel's initial density when available. Its fallback is the pre-trial density during a trial and the current base density otherwise.
- `display.try` requires a positive density. The first trial saves the current density. Each successful trial starts a 10-second restoration timer and preserves the original restore value. A failed replacement or cancellation leaves the existing timer armed. `display.confirm` clears the timer and keeps the trial density. If the timed restore fails, `display.cancel` or Daemon shutdown can retry the restore. Display calls require an attached Primary. A missing window manager returns `UNAVAILABLE`, a disconnected one returns `DISCONNECTED`, and a security rejection returns `PERMISSION_DENIED`. [DisplayDensity](../../daemon/src/main/kotlin/app/tekit/daemon/system/DisplayDensity.kt)
- `system.startActivity` is an exclusive Primary call that takes a flattened `package/activity` component and targets the Managed Profile. Daemon calls `IActivityManager.startActivityAsUser` as uid 1000 with a new-task explicit Intent. Activity Manager's dispatch result must name a successful start; another result returns `INTERNAL`. A refused caller returns `PERMISSION_DENIED` and an unavailable activity service returns `UNAVAILABLE`. [Activity start constraints](../primitives/09-system-context.md)
- `system.reboot` delegates to Android's `PowerManager`. A security rejection returns `PERMISSION_DENIED` and an unsupported operation returns `INTERNAL`. A reboot can interrupt the reply.
- `SystemTasks` reads up to 32 recent tasks in the target Managed Profile. It uses `IActivityTaskManager` on Android 10 and later, and `IActivityManager` on Android 9. It filters by installation state when the package service is available and converts task times to wall-clock time. Task snapshots are returned on a JPEG pipe.
- `ForegroundUsage` reads resume events for the target user from `since` to the time of the request using the session's usage stats service. It skips `ignoredActivities` by `package/class`, collapses consecutive resumes from the same package, and returns at most the latest 2,000 switches in event order.

## Package and Provider services

`FrameworkInstall` validates install requests, ensures the install allowlist entry for Main User operations, and uses one Android package installer session for a base APK and its splits in the specified user. Daemon closes the session handle after submission. If opening or preparing the session fails, or Android rejects the commit synchronously for invalid arguments or insufficient permission, Daemon abandons its session by ID. A transport failure during commit leaves submission uncertain. The install path verifies file sizes and digests, the commit result, and the installed version. Uninstall waits up to 60 seconds. An absent package counts as success and pending user confirmation maps to `PERMISSION_DENIED`. [Install primitive](../primitives/03-install.md)

`profile.install` uses the captured Managed Profile installer and package service. Primary writes the install allowlist entry before dispatch. Daemon validates the descriptor set, streams it into one session and reports the installed package facts. It writes no catalogue row and no allowlist entry.

Companion setup uses `SelfRegistration` to write the `app.tekit` row. Companion removal deletes the row. Catalogue review and Apply exclude `app.tekit`. [MDM operation contracts](mdm.md)

`update.install` uses the Primary session's installer and package service. Primary writes the install allowlist entry before dispatch; Daemon validates the candidate against Primary's signer and the fixed Android package metadata. It confirms the installed version code, version name, signer, size and digest before scheduling a restart from the installed APK. If an install or scheduling error occurs, Daemon schedules recovery from that path only when the same exact APK can be confirmed by readback. The RPC reports the original failure. [Primary update](installation.md#tekit-self-update)

[`Lifecycle.restartAfterReply`](../../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt) waits 500 milliseconds for the update reply and skips the restart if the holder is stopping. A failed handoff leaves the holder serving. On success, `stopAfterReply` closes the exclusive gate and allows a concurrent `system.restart` caller another 500 milliseconds to receive its reply before cleanup.

`ProviderClient` opens external Providers under the Daemon's system identity, retries unavailable Providers for up to 2 seconds, and maps failures to `RpcException`. `SettingsStore` uses the settings Provider for Secure and Global reads and writes, supplies `_user` for user-scoped calls, and serializes list updates. Global settings are device-wide. `IflyLogin` reads the OEM login Provider with a 1 MiB response limit. Missing user, school, or class data reports a signed-out state, and malformed data returns `PROTOCOL`. [Provider primitive](../primitives/01-provider.md)

## Upgrade contracts and code entry points

The socket name is shared with App liveness checks. The handoff request is shared by incoming and outgoing Daemon builds, and the entry argument format is shared by launchers and `DaemonMain`. Changes to these contracts require coordinated release and handoff verification. An update restarts Daemon from the installed Primary APK for the same target. The setup journal readers preserve recovery across supported formats.

Register generic and file methods with `Handlers` or `FileHandlers`, and methods that require exclusive access in `MutatingMethods`. Resources with the instance lifetime register exit hooks with `Lifecycle`.

| Code | Responsibility |
| --- | --- |
| [DaemonMain](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt), [DaemonTarget](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonTarget.kt), [DaemonRuntime](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt) | Startup, target checks, and resource initialization |
| [DaemonLock](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt), [Handoff](../../daemon/src/main/kotlin/app/tekit/daemon/Handoff.kt), [Lifecycle](../../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt) | Instance ownership, handoff, and shutdown |
| [AppBridgeTargets](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeTargets.kt), [DaemonServer](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt) | App user routing, caller authorization, and RPC dispatch |
| [MainScope](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt), [EnsureEngine](../../daemon/src/main/kotlin/app/tekit/daemon/ensure/EnsureEngine.kt) | Main User services and policy reconciliation |
| [CompanionSetupHandlers](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupHandlers.kt), [CompanionSetupFlow](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupFlow.kt), [CompanionSetupRecovery](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupRecovery.kt) | Setup, verification, and recovery |
| [FrameworkInstall](../../daemon/src/main/kotlin/app/tekit/daemon/install/FrameworkInstall.kt), [ProfileInstallHandlers](../../daemon/src/main/kotlin/app/tekit/daemon/install/ProfileInstallHandlers.kt), [UpdateFlow](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt) | Package installation and Primary update readback |
| [DisplayRouting](../../daemon/src/main/kotlin/app/tekit/daemon/DisplayRouting.kt), [SystemHandlers](../../daemon/src/main/kotlin/app/tekit/daemon/SystemHandlers.kt), [CoreHandlers](../../daemon/src/main/kotlin/app/tekit/daemon/CoreHandlers.kt) | Display and system operations |
| [SelfRegistration](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/SelfRegistration.kt) | Catalogue self row |
