# removal

Implementation contract for the two removal operations: `companion.remove` (main-user Companion and
main-user state) and `managedProfile.delete` (the daemon's managed profile). Their wire shapes and
exclusive classification are in [protocol.md](protocol.md); `companion.remove` shares the main-scope
restore items with [vpn-runtime.md](vpn-runtime.md); `managedProfile.delete` uses the profile
bindings in [bootstrap-helper.md](bootstrap-helper.md). Platform constraints are in
[`primitives/05-state.md`](../primitives/05-state.md),
[`primitives/07-hidden-api.md`](../primitives/07-hidden-api.md) and
[`primitives/10-bridge.md`](../primitives/10-bridge.md).

Device-only verification boundaries are in
[architecture/README.md § Failure boundaries and limits](../architecture/README.md#failure-boundaries-and-limits).

Code: [`CompanionRemoveHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionRemoveHandlers.kt),
[`CompanionRemoveScope.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionRemoveScope.kt),
[`ManagedProfileDeleteHandlers.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDeleteHandlers.kt),
[`ManagedProfileDelete.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDelete.kt),
[`ManagedProfileDeleteRules.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDeleteRules.kt),
[`ProfileDevices.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileDevices.kt),
[`ProductRuntime.kt`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt),
[`Uninstall.kt`](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt),
[`MaintenanceScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt),
[`TekitUiState.kt`](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt).

Both methods are called by the primary session, hold the exclusive gate, and return a failure list of
`{error: RpcError}`. Neither has a step list, a plan parameter or an offline path. The two methods
have separate handlers, failure types and result types.

## `companion.remove`

The operation acts only on the main user through `MainScope`; the managed target's services are not
read or written. It requires a valid managed daemon target and an attached primary session (the
handler returns `BAD_REQUEST`/`UNAVAILABLE` otherwise). The run order:

1. `mainScope.ensureEngine?.stop()` — stop the main Ensure loop so a pass cannot write the restored
   values back.
2. Probe whether `com.iflytek.mdmservice` is installed in the main user. A missing package skips the
   MDM helper-policy/self-row work; an unreadable package service records a failure and treats MDM as
   absent.
3. `restoreSystem`, best effort for every item, in this order:
   - remove `accessibility` from the main accessibility-services list; when the remaining list is
     empty and `accessibility_enabled` is not `0`, set it to `0`;
   - run `VpnRestore` in the main scope (always-on VPN selection when tekit owns it, App/mdmservice
     `activate_vpn` app ops to default, VPN confirm dialog to default). When the main App is absent,
     the App's own app-op failure (`restore the App's activate_vpn app op:`) is skipped and logged;
   - remove `vpn` from the main `icon_blacklist`;
   - clear `assistant` when it is tekit's `DockActivity` component;
   - clear the main `tekit_auto_activation_enabled` mirror when present;
   - restore `com.android.documentsui` to default enabled state;
   - remove tekit's, the engineering mode's and the current policy's `alwaysRunApps` entries from
     the main persistent-app list;
   - cancel the main display density trial (`mainScope.display.cancel()`).
4. `restoreHelperPolicy`, when mdmservice is installed: remove the two helper-policy rows
   (`USB_ADB_DEVICE`, `BLUETOOTH_DEVICE`), then send the MDM refresh.
5. If no failure is recorded, `removeSelfRegistration` (when mdmservice is installed): remove
   `app.tekit` from the main install whitelist first; if that succeeds, delete tekit's main MDM row;
   if that succeeds, send the MDM refresh. A failed whitelist removal leaves the row in place. An
   absent mdmservice makes this step a no-op.
6. If any failure is recorded at any point, `recoverAfterFailure` and return the failure list
   without scheduling the App removal: when a main companion session is attached, re-assert tekit's
   main self row and add `app.tekit` back to the install whitelist; then restart the main Ensure
   engine. The main App is not removed.
7. Resolve the main installer; a missing installer records one failure, runs the recovery and
   returns the list.
8. Schedule the main-user App removal 1 s after the reply. A successful removal or a `NOT_FOUND`
   outcome counts as removed. A failed removal logs, records `companion.remove could not remove the
   main-user app.tekit` in `system.status` and re-asserts the self row and whitelist when a main
   companion session is attached; a missing session leaves the registration unchanged.

The main App's row and whitelist are removed before the App removal, so a failed App removal
re-adds them. On the success path the main Ensure engine stays stopped; on every failure before the
reply it is restarted. The daemon stays serving in all cases: its target is the managed profile, not
the removed main App.

Scope of changes:

- main-user Companion `app.tekit` (after the reply), its MDM `APP_INFO` row and its
  `install_whitelist` entry (the row/whitelist step runs only when mdmservice is installed);
- main-user settings tekit set: accessibility component/flag, always-on VPN and app ops and VPN
  confirm dialog (through `VpnRestore`), VPN icon blacklist, assistant, auto-activation mirror,
  DocumentsUi enabled state, persistent-app entries, open display trial;
- the two helper-policy rows and the MDM refresh.

Not changed: the managed profile, managed applications and their catalogue rows, any other main-user
application or its row, the main profile marker, and the activation-suppression key. The operation
checks no profile owner.

Result: `CompanionRemoveResult(failures)`. An empty list means the cleanup completed and the main
App removal was scheduled after the reply; a non-empty list means the main App was not scheduled and
the cleanup was reverted as far as the recovery path allows. A post-reply App removal failure is
recorded in `system.status`, not returned. The failure message names the operation that failed (for
example `remove tekit's accessibility service from the main user: ...`); an `RpcException` keeps its
code, other exceptions become `INTERNAL`.

The App entry point is `ProductRuntime.removeCompanion`: it requires a connected daemon, writes
`CompanionSetupIntent.REMOVED` and persists it before the daemon call, then calls `companion.remove`
and publishes the progress/result message. When the intent write fails, the daemon call is not
started. The intent stays `REMOVED` for every outcome (success, returned failures, an exception or
an uncertain reply), so a later process does not create the main Companion automatically; the user
retries the removal or uses the explicit Maintenance setup retry. The daemon handler neither reads
nor writes the setup intent. The Maintenance action is enabled only with a connected daemon and no
other page operation; it has its own confirmation dialog. A non-empty failure list opens the failure
dialog. A failed RPC rethrows for the UI.

## `managedProfile.delete`

The operation deletes the daemon's managed profile and clears the main-user values that name it or
mirror its App. The handler requires an attached primary session and a valid managed daemon target
(`UNAVAILABLE`/`BAD_REQUEST` otherwise). It constructs the operation with:

- `ProfileDevices(system)` (profiles of user 0, `supportsDelete`, `deleteProfile`);
- marker read/write `Settings.Global.tekit_managed_profile_user` through the main-user settings
  provider;
- auto-activation mirror read/write `Settings.Global.tekit_auto_activation_enabled` through the
  main-user settings provider;
- `stopMainEnsure = mainScope.ensureEngine?.stop()`;
- `scheduleAfterReply` with a 1 s delay on the daemon scope;
- `shutdown = runtime.shutdown()`, `recordError = runtime.recordError`, `log = Log.i`;
- confirmation recheck interval 200 ms, `PROFILE_DELETE_CONFIRM_CHECKS = 10`.

Decision (`ManagedProfileDeleteRules.decide(target, profiles of user 0, marker)`):

| Condition | Action |
| --- | --- |
| target outside `1..99999` | `REFUSE` with `BAD_REQUEST` |
| no profile entry for target | `ALREADY_ABSENT`; clear marker only when it names target |
| target entry is not managed | `REFUSE` with `BAD_REQUEST` |
| target entry is managed | `DELETE` the target; clear marker only when it names target |

`markerNames(marker, target)` parses the marker as an integer in `1..99999` and compares it with the
target. A null, malformed or different marker is not cleared.

Sequence:

1. Read the profile list of user 0; unreadable → return one failure
   `read the profiles of user 0: ...`.
2. Read the marker; unreadable → return one failure `read tekit_managed_profile_user: ...`.
3. Decide. A refusal returns one `BAD_REQUEST` failure; the daemon stays serving.
4. `ALREADY_ABSENT`: stop the main Ensure engine; clear the marker when it names target; clear the
   auto-activation mirror; schedule shutdown after the reply; return the cleanup failure list. A
   marker/mirror cleanup failure is returned here.
5. `DELETE`: check `supportsDelete` (the hidden `removeUserEvenWhenDisallowed(int)` is exposed);
   an unsupported deletion method or an unreadable check returns one `UNAVAILABLE` failure and the
   daemon stays serving. Otherwise schedule `deleteNow` after the reply and return an empty failure
   list.
6. `deleteNow`: call `deleteProfile(target)`; recheck the profile list up to the confirm window. A
   profile that disappears confirms success and proceeds even when the call reported a failure; a
   profile that remains present after the window records the reported failure (or the literal
   message `managed profile <id> is still present after deletion`) in `system.status` and leaves the
   daemon serving with no cleanup. An unreadable profile list during the rechecks trusts a successful
   delete and treats a failed delete as unconfirmed.
7. On confirmed absence: stop the main Ensure engine; clear the marker only when it names the
   deleted profile (a read/write failure records `system.status`); clear the auto-activation mirror
   (a failure records `system.status`); log and shut the daemon down. The shutdown is the exit after
   the system has removed the managed Primary App with the profile.

Scope of changes: the target managed profile (the system removes its managed Primary, settings and
data with it), the `tekit_managed_profile_user` marker only when it names that target, and the
`tekit_auto_activation_enabled` mirror. The main Companion App, tekit's main-user MDM row and install
whitelist, other catalogue rows and other main-user settings are untouched. The operation sends no
MDM refresh, checks no profile owner and does not touch `install_whitelist`.

The main Companion stays installed after the profile deletion and has no daemon to serve it: the
Companion forwarder requires the daemon backhaul for its main-user TUN, so it establishes no TUN and
stops a live one when the daemon is gone (see [vpn-runtime.md](vpn-runtime.md)). If the user also
wants the main Companion removed, `companion.remove` runs before `managedProfile.delete`; after the
deletion the Managed Primary and its Maintenance action are gone and the platform uninstall is the
remaining path. The two operations are independent and do not cascade.

Result: `ManagedProfileDeleteResult(failures)`. An empty list means the deletion was scheduled (or
the profile was already absent with cleanup succeeding); preflight failures are returned and the
daemon stays serving; already-absent cleanup failures are returned; deletion/cleanup failures after
the reply are recorded in `system.status` and are not in the result. The operation is idempotent: an
absent profile returns success after the marker/mirror cleanup, and a successful delete whose
profile is reported by the list converges through the bounded rechecks. There is no offline
fallback; the App method requires a live daemon.

The App entry point is `ProductRuntime.deleteManagedProfile`: it requires a connected daemon, stops
the log collector, calls `managedProfile.delete`, and publishes the progress/result message. The
Maintenance action is a separate destructive action with its own confirmation dialog; both
Maintenance actions are available only with a connected daemon and no other page operation. A
non-empty failure list opens the failure dialog; a successful result keeps the UI busy because the
profile deletion removes the App after the reply (the App process may die). The operation does not
change `CompanionSetupIntent`; the retained main Companion is inert until a daemon is available
again or the platform uninstall removes it.

## App entry and UI facts

- Two `RemovalAction` values: `REMOVE_COMPANION` and `DELETE_MANAGED_PROFILE`. Each has its own
  title, summary, warning, running message and confirm label; each is confirmed in its own dialog
  and shown one at a time.
- `RemovalAction.available(daemonConnected, busy) = daemonConnected && !busy`. When no daemon is
  connected, both rows are disabled and the Maintenance page shows a hint to use the platform
  settings to uninstall the main Companion; no product removal call starts.
- The warning for `REMOVE_COMPANION` states that the main Companion, main-user settings and MDM row/
  whitelist are cleaned and the managed profile and its apps are not removed; the warning for
  `DELETE_MANAGED_PROFILE` states the profile, managed Primary, settings, data and current App are
  deleted and the main user side is kept.
- The failure dialog lists the returned `RpcError` messages, one per failed item; the success
  message comes from the published runtime message.
- The App's removal RPC wrappers do not write `ActivationAttempts`; the manual Status command does
  not either, and the only activation-attempt mark is written by
  `EngineerModeActivationService.startActivation` for an automatic activation. Neither removal
  operation writes the boot-suppression key (`system.stop` is the only writer).

## Upgrade notes

- The two operations have separate types, handlers and UI actions. Do not merge their results or
  reintroduce a shared step/plan contract; a change to one operation's scope is independent of the
  other.
- `companion.remove` must keep the main Ensure engine stopped while it restores main-user settings;
  on any failure before the reply it restarts the engine and re-asserts the self row/whitelist when a
  main companion session is attached. A new cleanup item belongs in the `restoreSystem` order and
  must be idempotent. The App writes `CompanionSetupIntent.REMOVED` before the call; the daemon
  handler does not own or write that intent.
- `companion.remove` removes the main Companion, its main-user settings, its self MDM row and the
  `app.tekit` install-whitelist entry; the managed profile, managed apps and the daemon stay.
  `managedProfile.delete` deletes the target profile and its app while keeping the main Companion.
  If both are wanted, the main-side removal runs first; after profile deletion only the platform
  uninstall removes the main Companion. The retained main Companion's forwarder has no daemon
  backhaul and therefore no TUN.
- `companion.remove` removes the whitelist before the self row and schedules the App removal after
  the reply. A new post-reply step must keep the reply free of the App removal and record its
  failure through `lastError`.
- `managedProfile.delete` clears the marker only when it names the target; it clears the mirror and
  stops the main Ensure engine before that cleanup. A new main-user mirror belongs in both cleanup
  paths and in the `ALREADY_ABSENT` continuation.
- The delete confirmation window (10 rechecks, 200 ms) and the 1 s reply delay are part of the
  operation. A longer system deletion must change the constants and the result semantics together;
  a profile remaining at the end of the window is not treated as removed.
- `managedProfile.delete` does not check the profile owner, does not send an MDM refresh and does not
  touch the main Companion's registration, row or whitelist. A new check or refresh belongs to design
  and must be added deliberately. The main Companion is designed to remain installed and inert until
  a daemon is available or the platform uninstall removes it; the forwarder's daemon dependency is
  the mechanism, not a removal of the main App.
- The operation relies on the system removing the managed App with the profile. A target daemon
  that exits after the confirmation must not be restarted from the deleted profile.
- `companion.remove` does not clear `tekit_managed_profile_user`; `managedProfile.delete` clears it
  only when it names the deleted target. A new main-user cleanup item must not touch that marker.

## Code paths

| Path | Role |
| --- | --- |
| `daemon/.../companion/CompanionRemoveHandlers.kt` | `companion.remove` run, cleanup, recovery, post-reply removal |
| `daemon/.../companion/CompanionRemoveScope.kt` | Targets, failure conversion |
| `daemon/.../profile/ManagedProfileDeleteHandlers.kt` | `managedProfile.delete` wiring |
| `daemon/.../profile/ManagedProfileDelete.kt` | Decision execution, confirmation, cleanup, shutdown |
| `daemon/.../profile/ManagedProfileDeleteRules.kt` | Profile rule decision and marker parse |
| `daemon/.../profile/ProfileDevices.kt` | Profile list, supports-delete, remove-user call |
| `daemon/.../system/VpnRestore.kt` | Main-scope VPN restore used by `companion.remove` |
| `app/.../ProductRuntime.kt` | Removal RPC wrappers and messages |
| `app/.../ui/Uninstall.kt`, `MaintenanceScreen.kt`, `TekitUiState.kt` | Two actions, dialogs, busy state |
