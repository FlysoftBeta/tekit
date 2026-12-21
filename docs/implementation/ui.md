# UI implementation

Primary hosts Settings, package installation, and Dock in the Managed Profile. Companion handles Main User Assistant requests, shows the Main User VPN page, and receives saved preferences through the Companion connection. The UI labels 域内 and 域外 refer to the Managed Profile and Main User, respectively. [Glossary](../glossary.md) · [App runtime](app.md) · [Product State](state.md)

<a id="界面入口与角色"></a>

## Open the launcher, Settings, or an install window

| Entry point | Behavior |
| --- | --- |
| [`MainActivity`](../../app/src/main/kotlin/app/tekit/MainActivity.kt) | The windowless launcher checks local management authority. Primary opens Settings. A disconnected Companion opens 管理域内连接. With a live connection, Companion requests automatic Activation and forwards a Dock request. If the request fails or Primary declines it, Companion opens 管理域内连接. |
| [`SettingsActivity`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt) | The Primary Settings host. External callers must hold `android.permission.DUMP`. It shows progress while `PrimaryState.prepareSettings` loads the product record and settles any pending installer configuration, then renders Settings or displays a preparation failure. It reads `app.tekit.installer.APP_CONFIG` only with a startup request matching the current user and build. The Bootstrap receipt also requires the Settings UI to be ready, resumed, and focused while the user is unlocked and management access is valid. [Installer configuration](state.md#installer-configuration) · [Startup receipt](bootstrap-helper.md#primary-readiness) |
| [`InstallActivity` and `OutsideInstallActivity`](../../app/src/main/kotlin/app/tekit/InstallActivity.kt) | Primary handles APK, APKS, APKM, and XAPK files through the exported install entry. The private outside entry opens a package selected in 域外应用 for Main User catalogue registration or installation. |
| [`DockActivity`](../../app/src/main/kotlin/app/tekit/DockActivity.kt) | Primary shows Dock. Companion forwards requests over the live connection. Primary decides whether Home mode allows Dock to open. An unsuccessful `ACTION_ASSIST` request closes quietly. |
| [`DockDocumentActivity`](../../app/src/main/kotlin/app/tekit/dock/files/DockDocumentActivity.kt) | Opens Dock from the Managed Profile's Files app after checking the document URI and Primary management authority. |
| [`MainUserVpnActivity`](../../app/src/main/kotlin/app/tekit/MainUserVpnActivity.kt) | The 域外 VPN launcher entry shows connection status and links to preference sharing. A live snapshot also exposes the VPN switch value, local policy and service state. |
| [`PrimaryConnectionActivity`](../../app/src/main/kotlin/app/tekit/sharing/PrimaryConnectionActivity.kt) | Primary starts 连接 Companion, tracks the pending request and manages read access from 管理 Companion 连接. |
| [`CompanionConnectionActivity`](../../app/src/main/kotlin/app/tekit/sharing/CompanionConnectionActivity.kt) | Companion shows the live preferences and local accessibility status in 管理域内连接. Either side can disconnect from its own page. |
| [`ProfileStatusAuthorizationActivity`](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAuthorizationActivity.kt) | Validates and accepts the Companion grant forwarded by Android. The exported receiver requires the app's signature permission `app.tekit.permission.CROSS_PROFILE_BRIDGE`. |

Each product window declares its required `RuntimeRole`. Settings, installation windows and 管理 Companion 连接 require Primary. The Main User VPN page, grant receiver and 管理域内连接 require Companion. The launcher and Dock accept either authorized role.

[`ManagementGatedActivity`](../../app/src/main/kotlin/app/tekit/ui/ManagementGatedActivity.kt) compares the current authority with the assembled process role at creation, on start and resume, on new intents, on window focus, and on management changes. Started windows subscribe to the Application’s owner change notifications. In the Managed Profile these include changes to the [work profile pointer](protocol.md#工作资料指针). If it stops selecting their user or required authority is lost, the gate hides the controls, closes the window, and opens the read-only [需要重新安装 Tekit](../../app/src/main/kotlin/app/tekit/ManagementStatusActivity.kt) page. Settings, install, Dock and the connection page require the selected work profile to belong to Main User’s profile group, with tekit as its active Profile Owner and access to local VPN policy.

If Android rejects registration of the owner receiver or the required pointer observer, the Application leaves the product runtime uninitialized. The launcher shows read-only reinstall guidance.

Companion's launcher, Assistant, VPN, connection page and grant receiver require Main User management authority and access to its local VPN policy. If the required authority is absent, the gate shows 需要重新安装域外 Tekit and asks the administrator to verify Main User ownership and the active admin component. A valid-role process opening an entry reserved for the other role closes it. The grant receiver cancels acceptance if management access is lost. [Management checks](app.md#management-checks) · [Manifest](../../app/src/main/AndroidManifest.xml)

<a id="dock-与安装窗口"></a>
<a id="open-dock-from-assistant"></a>

## Open Dock

设备 → Dock 打开方式 offers 长按主屏幕键, 悬浮窗 and 关闭. The default is 关闭. Choosing 长按主屏幕键 requires confirmed Companion installation, an idle Companion operation and a ready Daemon session. Daemon reconciles the Main User Assistant to `app.tekit/app.tekit.DockActivity` from the saved mode. Companion forwards Assistant or launcher requests over its live connection. Primary checks the current session, saved mode and installation record before opening Dock. Confirmed Companion removal resets this mode to 关闭. [Dock command](bridge.md#dock-command) · [DockOpenSettings.kt](../../app/src/main/kotlin/app/tekit/ui/DockOpenSettings.kt)

悬浮窗 enables a draggable button in the Managed Profile. If Android denies overlay access or the permission check fails, selecting this mode opens Android's permission settings and the Device page offers a recovery link. Primary shows the button when management access and the overlay grant are valid, the screen is interactive and unlocked, and Dock is closed. The button opens Dock locally.

While 悬浮窗 is selected, Primary subscribes to management changes and observes screen, activity and overlay permission changes. It retries failed Dock observer registrations every five seconds. Changing modes releases the Dock subscriptions and cancels retries. Losing overlay access hides the button without changing the saved mode. Restoring access brings the button back when the other display conditions hold. [FloatingDock.kt](../../app/src/main/kotlin/app/tekit/dock/FloatingDock.kt)

In the Managed Profile's Android Files app, the Tekit root contains 打开 Dock. Selecting the entry opens Dock and Back returns to Files. The read-only DocumentsProvider supplies the shortcut for an authorized Primary. The Files entry works with any saved Dock mode. [DockDocumentsProvider.kt](../../app/src/main/kotlin/app/tekit/dock/files/DockDocumentsProvider.kt)

The provider requires an assembled Primary runtime and checks live management access on every query and open. Primary notifies Files when Dock starts and on management changes. Files may cache a stale root if a notification fails.

The shortcut accepts only `ACTION_VIEW` with the local Dock document URI. If Files retained a valid shortcut after management access was lost, opening it shows read-only reinstall guidance. Invalid requests and requests to an authorized Companion close silently.

Primary checks authority again and shows Dock over the foreground app. A repeated Assistant intent keeps a visible panel in place and refreshes the opening if it was covered or paused. Recent task cards, snapshots and task controls are bound to a ready Daemon session. When Daemon is offline or disconnects while Dock is open, Dock shows the local app grid directly. Session changes invalidate the previous task board and controls. [DockScreen.kt](../../app/src/main/kotlin/app/tekit/ui/DockScreen.kt) · [DockController.kt](../../app/src/main/kotlin/app/tekit/dock/DockController.kt) · [PrimaryDockTasks.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryDockTasks.kt)

<a id="compose-导航与操作状态"></a>

## Navigate Primary Settings

[`TekitApp`](../../app/src/main/kotlin/app/tekit/ui/TekitApp.kt) renders the `PrimaryRuntime` snapshot and VPN flows. Its destinations appear in order as 概览, 应用, 网络, 设备, and 维护. Navigation moves from the bottom bar to a side rail at 600 dp. Ordinary pages are at most 720 dp wide. Pages with secondary content can use two columns from 760 dp, up to a total width of 1200 dp. [Layout components](../../app/src/main/kotlin/app/tekit/ui/SettingsUi.kt) · [Design constants](../../app/src/main/kotlin/app/tekit/ui/Design.kt)

[`Navigator`](../../app/src/main/kotlin/app/tekit/ui/Navigation.kt) keeps one selected destination and a route stack. Selecting a destination clears the stack. Back pops a route or returns to 概览. The network panel and configuration editor hide navigation. Compose saves page state by destination or route and releases state for routes removed from the stack. [`TekitUiState`](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt) shares one busy flag across the Settings pages. [`DisplayUiState`](../../app/src/main/kotlin/app/tekit/ui/DisplayUiState.kt) owns the density controls and trial dialog. [`MaintenanceUiState`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceUiState.kt) handles update volume prompts, Companion setup feedback and removal results. Primary owns the saved state and runs the requested operations. [`FilePickerDialog`](../../app/src/main/kotlin/app/tekit/ui/FilePicker.kt) shows a dismissible prompt to rerun Bootstrap when the shared storage deployment grant is missing.

<a id="页面行为"></a>
<a id="概览与状态"></a>

## Inspect status, activate Daemon, or repair accessibility

[`OverviewScreen`](../../app/src/main/kotlin/app/tekit/ui/OverviewScreen.kt) prioritizes a stopped or failed VPN when the saved switch is on, followed by Daemon readiness and Main User accessibility. It offers VPN startup or retry when Android policy is ready. Otherwise the VPN warning shows the policy status and links to 网络 for recovery. The normal summary shows the Daemon connection and VPN switch. Runtime and Daemon errors appear as details.

Primary shows the accessibility warning and the Status permission section only when its saved record confirms Companion installation. A lost connection preserves that record. Confirmed removal clears it. This distinction matters because Daemon reports `accessibility=false` both for a missing Companion and for disabled settings.

[`StatusScreen`](../../app/src/main/kotlin/app/tekit/ui/StatusScreen.kt) shows the handshake state, session details and local VPN service state. The VPN link opens 网络 while Daemon is offline. 手动激活 displays the command and copies it when the user taps 打开工程模式. 停止 Daemon sends `system.stop` after confirmation.

The 域外无障碍服务 row pairs Android configuration from Daemon with the service binding from Companion. Each reading is unknown when its connection is unavailable. A connected service takes priority over a stale disabled reading. If Android reports disabled and Companion has no confirmed binding, 修复无障碍设置 calls `system.repair` through Primary and displays the returned configuration. If Companion reports an unbound service and configuration is enabled or unknown, Overview directs the user to check the service in Companion.

The 自动激活 switch shows Primary's saved preference. An idle page allows turning it off while Daemon is offline. Turning it on requires a ready Primary session. Primary saves the preference, and Daemon applies the separate Main User mirror. Companion requires the enabled mirror and a fresh authorized read of the saved preference set to on before an automatic attempt, along with the other [Activation conditions](app.md#automatic-activation).

<a id="profile-status-sharing-ui"></a>
<a id="share-or-read-saved-preferences"></a>

## Manage the connection and read saved preferences

Primary opens 管理 Companion 连接 from 网络 or 运行状态 to inspect or disconnect its grant. Companion opens 管理域内连接 from 域外 VPN or when a launcher tap cannot open Dock. Under 域内保存的偏好, the page shows 自动激活偏好 and VPN 开关偏好 from the live snapshot as 设为开启 or 设为关闭. The page shows connection instructions when the grant is missing and 暂时无法读取域内偏好 when the saved values are unavailable. The foreground page rechecks the connection once per second and when the synchronized values change. When a snapshot expires or changes, the page hides the previous preferences and accessibility controls immediately, even if an Android settings read is pending. Each displayed snapshot belongs to the connection that supplied it, even when a replacement sends identical values.

With a live connection to Primary, Companion shows 域外无障碍. The resumed page checks the local service binding once a second. A live binding shows 已连接. Otherwise, Companion checks Main User's enabled service list and Android's accessibility switch. It shows 已配置，服务未连接 only when the list includes Tekit and the switch is on. A missing entry or a switch set to off shows 未启用. If a required read fails, the page shows 暂时无法读取状态. The page offers 打开 Android 无障碍设置 whenever the service is disconnected. [AccessibilityHealth.kt](../../app/src/main/kotlin/app/tekit/ui/AccessibilityHealth.kt)

Before opening Android accessibility settings, Companion checks that the selected profile and its persisted URI still authorize the same connection. The request expires if the page leaves the foreground or the connection changes during the check.

断开连接 on either side invalidates the grant, clears the live preferences and ends VPN forwarding. A grant release error shows a toast. The main process keeps the live connection available with the page closed. [Companion bridge](bridge.md#profile-status-sharing)

<a id="应用页"></a>

## Install, uninstall, and manage catalogue entries

[`AppsScreen`](../../app/src/main/kotlin/app/tekit/ui/AppsScreen.kt) changes the toolbar action and row controls with the selected tab.

| Tab | Toolbar and row actions |
| --- | --- |
| 我的应用 | 安装应用 opens a file for installation in the Managed Profile. The tab lists non-system packages in that profile, excluding `app.tekit`. Primary launches apps and requests Android uninstall confirmation locally, including while Daemon is offline. [`ProfileUninstall`](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileUninstall.kt) checks the full package inventory after Android reports success. The window saves the target and outcome across recreation. A failed list read hides the list and offers 重试. |
| 域外应用 | 选择安装包 opens the outside install window. Each row shows the Main User installation, MDM registration, and any pending install result. 卸载 requests package removal. 删除目录 removes the MDM row and warns that the OEM service can remove an installed app when it refreshes the catalogue. Each action has its own confirmation. 常驻 edits the always-run setting. |
| 系统应用 | 更新应用列表 starts a catalogue review. [`SystemAppsScreen`](../../app/src/main/kotlin/app/tekit/ui/SystemAppsScreen.kt) shows OEM catalogue rows outside the managed package set, excluding `app.tekit`. The installed version determines which install, update, or uninstall action is offered. Incomplete rows and rows with newer installed versions have no actions. Uninstall retains the catalogue row. |

`AppsUiState` calls `MainUserApps` for package changes and catalogue reads, and `PrimaryCatalogue` for deleting an Outside Apps registration. 域外应用 and 系统应用 share one catalogue response from a ready Daemon session. Returning to either tab refreshes the catalogue so actions reflect changes made while Settings was in the background. A refresh clears the prior observation and a session change invalidates an outstanding read. A failed read displays the error and disables row changes until a new read succeeds. Primary determines whether a package or catalogue request may have taken effect. Settings displays an operation-specific message for failures and unconfirmed outcomes. Outside Apps can show installed versions from the package service while catalogue registration is unknown. A successful catalogue refresh restores the row actions. [AppsUiState.kt](../../app/src/main/kotlin/app/tekit/ui/AppsUiState.kt)

The install window retains the prepared file, split selection and pending Android confirmation across Activity recreation in [`InstallViewModel`](../../app/src/main/kotlin/app/tekit/ui/InstallViewModel.kt). The resumed window can open each prompt once. Android handles confirmation. The window distinguishes a blocked app install, a profile restriction on unknown sources and a device-wide restriction. 缺少安装来源授权 prompts the user to rerun Bootstrap when policy permits installation.

If Android reports cancellation, the original window offers 重试. If Primary cannot confirm the outcome, including after a missing callback or mismatched package readback, the only action is 完成. A verified install offers 打开 when the app has a launch entry.

In 域外应用, 登记 MDM 目录 writes metadata. A known installed version mismatch blocks registration, and an unknown version requires explicit confirmation. After MDM 目录已登记, 返回安装包 takes the user back to the package for a separate install action. Installation requires matching catalogue metadata. An uncertain result shows 域外安装结果待核对 and offers only 关闭. Replacing an observed installed version with 常驻 enabled prompts a device restart. The Managed Profile install page warns that Android can share an app's package version across users. [`InstallScreen`](../../app/src/main/kotlin/app/tekit/ui/InstallScreen.kt) · [Installation and catalogue contracts](installation.md)

When the session is ready and settings are idle, 更新应用列表 fetches a plan through `PrimaryAppList`. [`AppListReviewState`](../../app/src/main/kotlin/app/tekit/ui/AppListReviewState.kt) checks the request and session generation. [`AppListReviewDialog`](../../app/src/main/kotlin/app/tekit/ui/AppListReviewDialog.kt) places blocked packages last and leaves their changes unchecked by default. The user can edit the blocklist and apply selected package changes. A session replacement or disconnect invalidates a pending plan or open review. A dispatched apply retains its own result and refreshes the catalogue. [MDM catalogue](mdm.md)

<a id="network-ui"></a>
<a id="网络代理面板与配置"></a>

## Control VPN and connect Companion

Primary's 网络 page shows the Managed Profile's Android VPN policy and service state. 高级 contains the saved VPN switch and a reminder to stay on Boot Network while VPN is off. The reminder also appears on 网络 when the switch is off. `PrimaryVpn` saves and publishes switch changes and signals policy reconciliation. Overview and 网络 offer startup or retry when the saved switch is on, policy is ready and the service is stopped or failed. Both actions wake the watcher and leave the saved switch unchanged. These controls work while Daemon is offline. [NetworkScreen.kt](../../app/src/main/kotlin/app/tekit/ui/NetworkScreen.kt) · [NetworkAdvancedScreen.kt](../../app/src/main/kotlin/app/tekit/ui/NetworkAdvancedScreen.kt) · [PrimaryVpn.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt)

Each role uses `ProfileVpnPolicy` within its Android user to configure Always-on VPN and Lockdown. Android grants service authorization. The policy row reports when configuration or authorization is needed, another app owns Always-on VPN, or policy cannot be read. [ProfileVpnPolicy.kt](../../app/src/main/kotlin/app/tekit/vpn/ProfileVpnPolicy.kt) · [VPN runtime](vpn-runtime.md)

While disconnected, Companion shows the connection status, explains that reading the switch requires a connection and offers 管理域内连接. The local policy, service and recovery controls appear only with a live snapshot. Companion points to Primary's 网络 → 高级 page for switch changes. It offers 启动 VPN when the switch is on, its service is stopped or failed, and policy is ready or can be reconciled locally.

When VPN intent is on, either page offers 授权 Tekit VPN if Android consent is needed. It also offers 打开 Android VPN 设置 when authorization or configuration is missing, another package owns Always-on VPN, or policy is unavailable. After consent, the page rechecks Android policy. `PrimaryVpn` and `CompanionVpnStartup` check local authority and the current intent before retrying. Companion requires the live Primary connection throughout recovery. [VpnRecovery.kt](../../app/src/main/kotlin/app/tekit/ui/VpnRecovery.kt)

网络 shows the saved Companion installation record and live connection status separately. While disconnected, the page offers installation or reinstallation through a ready Daemon. 连接 Companion appears when there is no active grant. The [UX launcher](../../app/src/main/kotlin/app/tekit/ui/CompanionConnectionLauncher.kt) checks Primary authority and opens the connection activity from a resumed Settings window. The activity forwards one URI grant to Companion. Companion validates and accepts the grant, and the activity returns to 网络. A launch failure shows a snackbar and a grant acceptance failure shows a toast. An established grant can reconnect after a temporary interruption. The Network page links to 管理 Companion 连接. [Cross-profile handoff](bridge.md#cross-profile-handoff)

网络 also provides 本地策略 and shows the controller address and secret while the core is running. 获取请求来源 saves the process lookup preference and requests a reload when the core is running. 重新加载内核 is available while the core is running and no reload is in progress. [`ProxyScreen`](../../app/src/main/kotlin/app/tekit/ui/ProxyScreen.kt) shows 网络面板 in a WebView when the core is running. [`ConfigEditorScreen`](../../app/src/main/kotlin/app/tekit/ui/ConfigEditorScreen.kt) validates and atomically saves configuration in the mihomo profile directory. Saved changes take effect on reload or service startup.

<a id="设备与密度试调"></a>

## Open local admin or apply a display density trial

[`DeviceScreen`](../../app/src/main/kotlin/app/tekit/ui/DeviceScreen.kt) provides 本地管理员, 显示密度, and the settings for `usbDebugging`, `allowDocumentsUi`, and `allowBluetooth`. 本地管理员 requires a running VPN and ready Daemon. Primary starts the five-minute login window and asks Daemon to open the OEM login screen.

A density trial uses 70–150% of the baseline dpi supplied by Primary. The control requires a current baseline. Once Daemon applies the temporary density, the user has ten seconds to confirm it. Dismissing the dialog, leaving Settings, or letting the timer expire requests cancellation. A failed confirmation restores the previous value in the UI. [Display trial records and rollback](state.md#业务写入边界)

<a id="维护更新与移除"></a>

## Update tekit, set up Companion, or remove an installation

[`MaintenanceScreen`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt) shows the running product version and Android version code. The update summary identifies the selected release by its saved product version, including after a restart. 安装更新包 opens a picker for a complete `*.tar.zst` or first volume. It requires a ready Daemon and stays disabled while Primary waits for confirmation of an update. The summary distinguishes waiting for an installation result from verifying an installed APK. If an earlier picker returns during verification, Settings shows the current summary. Each volume request opens its own picker in the directory of the preceding file. The picker answers only that request. Closing Settings cancels an outstanding request and releases the waiting reader. [Self-update contract](installation.md#tekit-安装更新)

Maintenance observes Primary’s live Companion operation, including automatic setup and work that started before the page opened. While 正在安装与配置域外 Companion or 正在移除域外 Companion is visible, Maintenance disables setup, removal, profile deletion and update submission. Starting an operation closes a pending removal confirmation or initial update picker. Diagnostics and logs remain available.

Network and Maintenance offer 安装并连接域外 Companion when installation is unconfirmed and 重新安装并连接域外 Companion when the record confirms installation. Both require a ready Daemon session. Primary saves `PENDING`, runs setup and records the installation result. If Daemon confirms the package but reports a setup failure, the page shows the error and offers reinstall without launching a connection. [Companion setup](app.md#daemon-attachment-and-companion-setup)

First-time automatic setup and both install actions use the same [connection handoff](bridge.md#cross-profile-handoff) as 连接 Companion. Once setup is confirmed and saved, Primary checks the installation record, operation, live Companion session and URI grant independently of Daemon. The window supplies its foreground eligibility and launches the connection when Primary offers it. Pausing the window cancels the handoff request. Primary retains the installation result even if connection fails. Automatic setup skips the handoff when Primary already has a confirmed installation.

移除域外 Companion and 删除工作资料 require a ready Primary session and have separate confirmations and results. A change in the session generation dismisses a pending confirmation. An unconfirmed result asks the user to check Android Settings before retrying. Android can stop Primary during profile deletion before the reply arrives. [`RemovalAction`](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt) · [Removal operations](removal.md)

<a id="日志"></a>

## Read or capture logs

[`LogsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogsScreen.kt) shows a virtualized log view with source and severity filters, keywords, event markers, and a waterfall. The user can select 采集当前 or open a specific event through a content URI. [`LogSettingsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogSettingsScreen.kt) edits capture settings, boot triggers, keywords, presets, trigger windows, and buffer capacity, and can clear the buffer. Primary's product record owns the settings and filters. The pages read the shared log buffer. [Log capture and reads](app.md#primary-log-capture-and-reads)
