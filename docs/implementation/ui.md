# ui

Implementation contract for the App's Activities, the Compose shell, the page/dialog structure, the
Maintenance removal entries and the role gates. Page data and actions live in the App runtime
([app.md](app.md), [state.md](state.md)); removal semantics are in [removal.md](removal.md).

Code: [`MainActivity.kt`](../../app/src/main/kotlin/app/tekit/MainActivity.kt),
[`SettingsActivity.kt`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt),
[`DockActivity.kt`](../../app/src/main/kotlin/app/tekit/DockActivity.kt),
[`InstallActivity.kt`](../../app/src/main/kotlin/app/tekit/InstallActivity.kt),
[`ui/TekitApp.kt`](../../app/src/main/kotlin/app/tekit/ui/TekitApp.kt),
[`ui/TekitUiState.kt`](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt),
[`ui/Navigation.kt`](../../app/src/main/kotlin/app/tekit/ui/Navigation.kt),
[`ui/SettingsUi.kt`](../../app/src/main/kotlin/app/tekit/ui/SettingsUi.kt),
[`ui/Design.kt`](../../app/src/main/kotlin/app/tekit/ui/Design.kt),
[`ui/Uninstall.kt`](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt),
[`ui/MaintenanceScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt),
[`ui/OverviewScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/OverviewScreen.kt),
[`ui/AppsScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/AppsScreen.kt),
[`ui/SystemAppsScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/SystemAppsScreen.kt),
[`ui/NetworkScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/NetworkScreen.kt),
[`ui/DeviceScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/DeviceScreen.kt),
[`ui/StatusScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/StatusScreen.kt),
[`ui/LogsScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/LogsScreen.kt),
[`ui/ConfigEditorScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/ConfigEditorScreen.kt),
[`ui/ProxyScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/ProxyScreen.kt),
[`dock/`](../../app/src/main/kotlin/app/tekit/dock),
[`AndroidManifest.xml`](../../app/src/main/AndroidManifest.xml).

## Activities and role gates

| Component | Exported / launcher | Role gate | Behavior |
| --- | --- | --- | --- |
| `MainActivity` | Launcher entry, no window | `PRIMARY` opens `SettingsActivity`; `COMPANION` attempts automatic activation and starts its `DockActivity` Assistant trampoline; other roles finish | Launcher entry; the explicit Companion start uses `ACTION_ASSIST` and `FLAG_ACTIVITY_NEW_TASK` |
| `SettingsActivity` | Exported | `role != PRIMARY` finishes without composing | The Compose shell host; applies the installer appConfig extra before `setContent` |
| `InstallActivity` | Exported package viewer (APK/APKS/APKM/XAPK) | Only `PRIMARY`; every other role finishes without inspecting the package | Inspects the opened package, confirms, then installs through the runtime |
| `DockActivity` | Exported `ASSIST` | `PRIMARY` composes the real dock UI; `COMPANION` runs the bounded forwarding trampoline; other roles finish | Managed Primary: real dock over the app in front. Companion: waits for the daemon/companion session, calls `dock.open`, then finishes; no UI on failure |
| `EngineerModeActivationService` | Accessibility service | Only `COMPANION` becomes the current service and starts automation | Activation execution; see [app.md](app.md) |

`SettingsActivity` uses `enableEdgeToEdge`, reads `EXTRA_INSTALLER_APP_CONFIG` (`app.tekit.installer.APP_CONFIG`)
and calls `runtime.applyInstallerConfig` when non-empty, then sets `TekitTheme { TekitApp(runtime) }`.
Its manifest declares `configChanges="density|screenSize|smallestScreenSize|screenLayout|orientation"`
and `windowSoftInputMode="adjustResize"`.

`DockActivity` is role-gated by `DockEntryPolicy`. In the Managed Primary it composes the real
`DockScreen` over the app in front through `DockController`; `TekitApplication` arms
`DockController.start` for `PRIMARY` so the grid, icons and history load before the first opening.
In the Companion it composes no UI: it waits up to 5 s (60 s while `DaemonRegistry.isAttaching()`)
for the daemon and companion session, calls `dock.open`, retries only `UNAVAILABLE`,
`DISCONNECTED` and `PERMISSION_DENIED` while time remains, and finishes; a timeout or unavailable
daemon opens nothing. Other roles finish. The Assistant setting in the main user points to this
component, so the main-user gesture reaches the Companion trampoline and the daemon opens the
managed Primary's fixed dock.

`InstallActivity` hosts `InstallViewModel` (`AndroidViewModel`, so an Activity recreation keeps the
prepared files) and the `InstallScreen`. `InstallPackages.prepare` inspects the source; the screen
states are `Preparing`, `Ready(facts)`, `Installing(facts)`, `Done(facts, launch, restartDevice)` and
`Failed(facts?, message)`. Split selection toggles and resets; a retry returns to the confirmation;
`Done` reports whether a replaced package is in `alwaysRunApps` (its persistent process keeps the
replaced APK until a device restart). The screen can open tekit's own Activity, launch the installed
App, or close. `InstallActivity` does not show the Primary shell.

The manifest's `BridgeProvider` (`app.tekit.bridge`, exported) and `LogContentProvider`
(`app.tekit.logs`, not exported) support the processes; their contracts are in
[bridge.md](bridge.md) and [app.md](app.md). `BootReceiver` is not exported and handles
`BOOT_COMPLETED`.

## Compose shell

`TekitApp(runtime)`:

- collects `runtime.snapshotFlow`, `VpnController.state` and `kernelReload`;
- creates `TekitUiState(runtime, context, scope, snackbarHostState)` and a saved `Navigator`;
- observes `snapshot.daemonConnected` into `ui.onDaemonConnectionChanged`;
- cancels an open density trial when the shell is disposed (`ui.cancelTrialOnExit`);
- owns the VPN consent launcher; an OK result calls `runtime.startVpn()`;
- owns the file pickers (install picker opens `InstallActivity`; update picker calls `ui.updatePackage`)
  and the volume picker for split updates;
- owns the dialogs: density trial (10 s countdown), application-list review, removal failure and the
  shared snackbar.

Layout:

- `Destination` values, in navigation order: `Overview`, `Apps`, `Network`, `Device`, `Maintenance`.
- At `maxWidth < RailMinWidth` (600 dp) the destinations are a bottom `NavigationBar`; at or above it
  they are a `NavigationRail`. `PageMaxWidth` is 720 dp; pages with a secondary column switch to two
  columns at 760 dp and cap at 1200 dp.
- `Navigator` holds one destination and a stack of `Route` values: `Status`, `LocalPolicy`, `Logs`,
  `LogSettings` (normal pages) and `Proxy`, `Config` (full-screen; the navigation is hidden). The
  stack is saveable through `Navigator.Saver`; `select` clears the stack; `back` pops or returns to
  Overview. `BackHandler` is enabled when `canGoBack`.
- Each page's state is kept through `rememberSaveableStateHolder`, keyed by destination/route; a page
  removed from the stack loses its saved state.
- `PageContent` is the shared scrolling column; `SettingsSection`/`SettingsItem`/`LinkItem`/
  `SwitchItem`/`DetailRow`/`Hint`/`HeroCard`/`ConfirmDialog`/`PageTopBar` are the row and dialog
  primitives in `SettingsUi.kt` and the screens. Icons come from `TekitIcons`; the theme is
  `TekitTheme` with seeded colors.

`TekitUiState` is the transient screen state owner: `busy` (one page operation at a time), `appsTab`,
the system catalogue (`systemApps`, loading/error, per-package `systemBusy`, generation), the
application-list update state (`Idle`, `Planning`, `Review`, `Applying`, `Done`, `Failed`), the density
baseline/percent/trial/unavailable flags, the last removal failure and the volume request. It runs
blocking runtime calls on `Dispatchers.IO` and publishes results on the Main dispatcher; failures
become snackbar messages. `busy` guards install, uninstall, display, removal, update,
application-list and setup-retry operations. `retryCompanionSetup` requires a connected daemon, runs
`runtime.retryCompanionSetup()` on the IO dispatcher, and shows the runtime's `lastError` when the
request is refused or the retry reports a failure. The retry records `PENDING` and runs through the
handshake's policy and permission precondition; it does not request `companion.setup` directly.

## Pages

### Overview

`OverviewScreen` chooses the first `StatusIssue` in order: `Daemon` (not connected), `Vpn` (`vpnWanted`
and the service is neither Running nor Starting), `Permissions` (the permission snapshot is incomplete
for the VPN state). The hero offers the matching action (`startVpn`, `repairPermissions`); a non-null
issue links to Status. It shows the daemon and runtime `lastError` lines when present.

### Apps

`AppsScreen` has two tabs:

- **我的应用 (`MINE`)**: the `managedApps` list. Each row shows the installed facts, the keep-running
  chip (`alwaysRunApps` config) and an uninstall icon (enabled with a live daemon and not busy) with a
  confirmation. The top-bar install action is enabled with a live daemon and opens the package
  picker. A hint shows the last install message and the always-run summary.
- **系统应用 (`SYSTEM`)**: the catalogue of `mdm.apps` rows after removing `app.tekit`, managed and
  scoped packages. It is a `LazyColumn`; status decides the row action (install/update/uninstall; an
  invalid or version-ahead row is not actionable). An uninstall has its own confirmation. The
  top-bar "更新应用列表" action is enabled only with a live daemon, not busy, no system row busy and no
  open review; it starts the fetch/plan. A review dialog lets the user select planned changes:
  blocklisted packages start unselected and are shown last; the blocklist can be edited and saved at
  once. The dialog applies only selected `(package, change)` keys or dismisses.

The system tab's list is refreshed at daemon attach and after install/uninstall/apply; a stale reply
is dropped by a generation counter.

### Network

`NetworkScreen` contains:

- the VPN master switch and state; the switch is disabled without a live daemon; enabling goes through
  the system consent flow in `TekitApp`, disabling opens a confirmation dialog;
- the filter section: telemetry blocking switch and the local-policy entry (`LocalPolicyScreen` with
  the five switches);
- while the core is running, the controller and secret detail rows;
- the kernel section: metacubexd panel (enabled while the VPN is Running/Starting), mihomo config
  editor, process-lookup switch (saved, and a reload is requested while running), and kernel reload
  with its state label (enabled only while Running and not already reloading);
- the panel (`ProxyScreen`) shows the dashboard in a `WebView` for the running controller/secret,
  a status for Starting/Stopped/Failed, and a reload banner; a successful reload is dismissed after
  3 s.

`ConfigEditorScreen` is the full-screen mihomo home editor over `MihomoConfigStore(ProfileStore.homeDir)`:
directory tree, text editor with dirty tracking and undo, atomic save, create/rename/delete dialogs,
and profile validation through `MihomoCore.validate`; the config directory hides mihomo's `ui/` and
cache files. Saving the profile affects the next kernel reload or service start.

### Device

`DeviceScreen` contains the local-admin entry, the display-density control and the restriction
switches (`usbDebugging`, `allowDocumentsUi`, `allowBluetooth`). The density control adjusts 70–150 %
in steps against the measured baseline; Apply persists the trial record before `display.try`, then a
10 s dialog offers confirm (keeps the density) or cancel (restores the previous density). Leaving the
shell with an open trial calls `cancelDisplayTrial`; a failed confirm restores the previous displayed
percentage; a failed cancel keeps the persisted trial. The local-admin entry requires a running VPN
and a live daemon; it activates the five-minute window before starting the OEM admin login through
the daemon. A disabled density baseline shows the unavailable/loading text and cannot adjust.

### Maintenance

`MaintenanceScreen` has:

- **Update**: version row, the update-package picker (enabled with a live daemon and not busy),
  and the update summary from the runtime; the picker accepts a whole `*.tar.zst` or its first volume
  and the split-volume requests open the next picker.
- **Main Companion setup**: a section that is always shown and offers the explicit retry for every
  recorded `companionSetupIntent` (`PENDING`, `REMOVED`, `DONE`). The row is enabled with a live
  daemon and no busy operation. `REMOVED` uses “重新设置主侧 Companion” and its removal/reinstall
  summary; `PENDING` uses “重试主侧 Companion 设置” and the incomplete-setup summary; `DONE` uses
  “重新设置主侧 Companion” and the summary that an externally removed or reconfigured placement is
  repaired on request and is not re-created automatically. The action calls the retry, which
  records `PENDING` and drives a handshake; the handshake's successful policy push and permission
  read request `companion.setup`, so the retry cannot bypass the policy precondition.
- **Remove**: exactly two independent destructive `RemovalAction` rows — `REMOVE_COMPANION` and
  `DELETE_MANAGED_PROFILE`. Each has its own title/summary/warning/confirm label and its own
  confirmation dialog; each is enabled only with a live daemon and no busy operation. When no
  daemon is connected, both rows are disabled and a hint points the user to the platform settings
  uninstall for the main Companion. A non-empty
  failure result opens a failure list dialog; a successful result shows the runtime message. The
  managed-profile action may end this App after the reply.
- **Diagnostics**: the status link and the logs entry (with collecting state); it opens the logs
  page.

### Status and logs

`StatusScreen` shows the daemon/session state, the VPN connection shortcut, the permissions snapshot
(with repair), and the activation section. The activation section has the auto-activation switch
(`activation_auto`) and the manual command; a separate confirmed "stop daemon" action appears when
connected. The switch reads `snapshot.state.config.autoActivation`, is enabled only with a connected
daemon and no busy operation, and calls `onUpdateConfig { it.copy(autoActivation = checked) }`; while
disconnected its summary states that a daemon connection is required to change it. The value
persists to `AppConfig` and reaches the daemon through the device policy; the main-user mirror is
the daemon ensure's delivery of that product state. The manual command is
`DaemonCommand.command(installedSourceDir, currentUserId())`, copied to the clipboard before
opening the engineering mode; it writes no script and no attempt mark. The activation section has
no separate direct-activation control or accessibility-settings link. Stopping uses `system.stop`;
the daemon writes the boot suppression.

`LogsScreen` shows the virtualized log stream, source/level/keyword filters, event markers and
waterfall, a "采集当前" action, an external open of one event (content URI) and the log settings
entry. `LogSettingsScreen` edits `logCollect` (enable, boot trigger, keywords, presets, per-trigger
window, buffer size), clears stored lines and opens the persisted filter. The log page uses the
shared log buffer; it has no product-state file of its own.

## Upgrade notes

- `SettingsActivity` is the only Primary shell host. Any new Activity that should show Primary UI
  must enforce the same role gate; `MainActivity`, `DockActivity`, `InstallActivity` and the
  activation service gate by `RuntimeRole`. The Companion's `DockActivity` path is a trampoline with
  no UI; the real dock is composed only in the Managed Primary's `DockActivity`.
- `TekitUiState` is transient; product facts are read from `ProductRuntime.snapshot`/`state`. New
  persistent UI state belongs in `AppState` (with a codec version bump) or in a documented device
  setting, not in Compose state.
- The Maintenance setup retry is always present for every recorded intent: `PENDING` retries an
  incomplete setup, `REMOVED` restores a user-removed main Companion, and `DONE` repairs a placement
  removed or reconfigured outside the product. `DONE` never creates a missing main Companion
  automatically. The retry records `PENDING` and goes through the handshake's policy and permission
  precondition; it never requests setup directly. A new intent value must update the label/summary
  table and the runtime retry.
- The auto-activation switch is product state in `AppConfig.autoActivation`; the Status page edits
  it through `ProductRuntime.updateConfig` and the daemon main ensure mirrors it to the main user.
  With no daemon the switch is disabled and states that a connection is required to change it.
- The two Maintenance removal actions are separate `RemovalAction` values with separate confirm
  dialogs and separate failure types. A new removal action needs its own enum value, dialog text,
  RPC wrapper and failure dialog; do not reuse one plan/step dialog. When no daemon is connected,
  the rows are disabled and the disconnected hint names the platform settings uninstall for the
  main Companion.
- The density trial dialog and the App-persisted trial record are paired: the App writes the record
  before `display.try`, confirms/cancels through the daemon, and clears the record only after a
  successful cancel. A new lifecycle path must not settle a trial without the daemon.
- The Compose shell names the runtime's `Snapshot`/`LogsState` and `VpnState` flows; UI state names
  are part of the page wiring. Keep the page-to-runtime calls on the IO dispatcher and the published
  state on the Main dispatcher.
- The appConfig extra is applied in `SettingsActivity` before the first frame; only the managed
  Primary receives it from the bootstrap.
- The managed Primary's `DockActivity` composes the real dock; the Companion's `DockActivity` is the
  Assistant trampoline that forwards the fixed `dock.open` and finishes. The Assistant setting owner
  is the daemon's main ensure (`assistant` -> `app.tekit/app.tekit.DockActivity`); changing the dock
  entry component means updating that setting target and the dock activity contract together.

## Code paths

| Path | Role |
| --- | --- |
| `app/.../MainActivity.kt`, `SettingsActivity.kt`, `DockActivity.kt`, `InstallActivity.kt` | Activities and role gates |
| `app/.../ui/TekitApp.kt` | Shell, navigation, dialogs, page wiring |
| `app/.../ui/TekitUiState.kt` | Transient page state and actions |
| `app/.../ui/Navigation.kt`, `Design.kt`, `SettingsUi.kt`, `TekitIcons.kt`, `Theme.kt` | Navigation, layout, row/dialog primitives |
| `app/.../ui/OverviewScreen.kt`, `StatusScreen.kt` | Overview and status |
| `app/.../ui/AppsScreen.kt`, `SystemAppsScreen.kt`, `AppListReviewDialog.kt`, `AllApps.kt` | Managed and system apps, review |
| `app/.../ui/NetworkScreen.kt`, `ProxyScreen.kt`, `ConfigEditorScreen.kt`, `DashboardView.kt` | VPN/network, panel, editor |
| `app/.../ui/DeviceScreen.kt` | Display and restrictions |
| `app/.../ui/MaintenanceScreen.kt`, `Uninstall.kt` | Maintenance and the two removal actions |
| `app/.../ui/LogsScreen.kt`, `LogSettingsScreen.kt`, `LogWaterfallPane.kt` | Logs |
| `app/.../ui/InstallScreen.kt`, `InstallActivity.kt` | Package install UI |
| `app/.../ui/DockScreen.kt`, `app/.../dock/*` | Managed Primary's real dock UI, controller, cache and history |
