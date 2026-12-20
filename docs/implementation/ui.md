# UI implementation

Primary hosts Settings, package installation, and Dock in the Managed Profile. Companion handles Main User Assistant requests, shows the Main User VPN page, and reads saved preferences through status sharing. The UI labels 域内 and 域外 refer to the Managed Profile and Main User, respectively. [Glossary](../glossary.md) · [App runtime](app.md) · [Product State](state.md)

<a id="界面入口与角色"></a>

## Open the launcher, Settings, or an install window

| Entry point | Behavior |
| --- | --- |
| [`MainActivity`](../../app/src/main/kotlin/app/tekit/MainActivity.kt) | The windowless launcher checks local management authority. Primary opens Settings. Companion requests automatic Activation and opens its own Dock entry with `ACTION_ASSIST`. |
| [`SettingsActivity`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt) | The Primary Settings host. External callers must hold `android.permission.DUMP`. It shows progress while `PrimaryRuntime.prepareSettings` prepares the product record, then renders Settings or displays a preparation failure. It processes `app.tekit.installer.APP_CONFIG` only with a startup request matching the current user and build. The Bootstrap receipt also requires the Settings UI to be ready, resumed, and focused while the user is unlocked and management access is valid. [Startup receipt](bootstrap-helper.md) |
| [`InstallActivity` and `OutsideInstallActivity`](../../app/src/main/kotlin/app/tekit/InstallActivity.kt) | Primary handles APK, APKS, APKM, and XAPK files through the exported install entry. The private outside entry opens a package selected in 域外应用 for Main User catalogue registration or installation. |
| [`DockActivity`](../../app/src/main/kotlin/app/tekit/DockActivity.kt) | The exported `ASSIST` entry. Primary shows Dock and Companion forwards the request through Daemon. |
| [`MainUserVpnActivity`](../../app/src/main/kotlin/app/tekit/MainUserVpnActivity.kt) | The 域外 VPN launcher entry. It shows Main User policy, service state, and the cross-profile session, and links to saved preferences. |
| [`ProfileStatusSharingActivity`](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusSharingActivity.kt) | The private status sharing page. Primary can start or revoke sharing and Companion can read preferences or revoke access. It also handles the first stage of 连接 Companion. |
| [`ProfileStatusAuthorizationActivity`](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAuthorizationActivity.kt) and [`CrossProfileVpnAuthorizationActivity`](../../app/src/main/kotlin/app/tekit/vpn/CrossProfileVpnAuthorizationActivity.kt) | Companion accepts and validates the separate grants forwarded by Android. The exported receivers require the app's signature permission `app.tekit.permission.CROSS_PROFILE_BRIDGE`. |

[`ManagementGatedActivity`](../../app/src/main/kotlin/app/tekit/ui/ManagementGatedActivity.kt) checks access at creation, on start and resume, on new intents, on window focus, and on owner-change broadcasts. Started Primary windows also observe the [work profile pointer](protocol.md#工作资料指针). If it stops selecting their user or required authority is lost, the gate hides the controls, closes the window, and opens the read-only [需要重新安装 Tekit](../../app/src/main/kotlin/app/tekit/ManagementStatusActivity.kt) page. Settings, install, Dock and status sharing require the selected work profile to belong to Main User’s profile group, with tekit as its active Profile Owner and access to local VPN policy.

Companion's launcher, Assistant, VPN, status sharing page and grant receivers require Main User management authority and access to its local VPN policy. If the required authority is absent, the gate shows 需要重新安装域外 Tekit and asks the administrator to verify Main User ownership and the active admin component. A valid-role process opening an entry reserved for the other role closes it. Grant receivers cancel acceptance if management access is lost. [Management checks](app.md#management-checks) · [Manifest](../../app/src/main/AndroidManifest.xml)

<a id="dock-与安装窗口"></a>

## Open Dock from Assistant

Companion's [forwarding activity](../../app/src/main/kotlin/app/tekit/DockActivity.kt) requests Primary's Dock using `dock.open` through [`CompanionRuntime`](../../app/src/main/kotlin/app/tekit/companion/CompanionRuntime.kt). It polls every 100 ms for up to five seconds, with a 60-second bound while Daemon is attaching. The retryable responses are `UNAVAILABLE`, `DISCONNECTED`, and `PERMISSION_DENIED`. The forwarding activity closes after dispatch, failure, or timeout. The Main User Assistant component is `app.tekit/app.tekit.DockActivity`.

Primary checks authority again and shows [`DockScreen`](../../app/src/main/kotlin/app/tekit/ui/DockScreen.kt) over the foreground app. [`DockController`](../../app/src/main/kotlin/app/tekit/dock/DockController.kt) refreshes the board on resume. A repeated Assistant intent keeps a visible panel in place and refreshes the opening if the panel was covered or paused. The app grid works locally. Recent tasks, usage history, and snapshots depend on [task operations](../../app/src/main/kotlin/app/tekit/primary/PrimaryDockTasks.kt) bound to a ready Daemon session.

<a id="compose-导航与操作状态"></a>

## Navigate Primary Settings

[`TekitApp`](../../app/src/main/kotlin/app/tekit/ui/TekitApp.kt) renders the `PrimaryRuntime` snapshot and VPN flows. Its destinations appear in order as 概览, 应用, 网络, 设备, and 维护. Navigation moves from the bottom bar to a side rail at 600 dp. Ordinary pages are at most 720 dp wide. Pages with secondary content can use two columns from 760 dp, up to a total width of 1200 dp. [Layout components](../../app/src/main/kotlin/app/tekit/ui/SettingsUi.kt) · [Design constants](../../app/src/main/kotlin/app/tekit/ui/Design.kt)

[`Navigator`](../../app/src/main/kotlin/app/tekit/ui/Navigation.kt) keeps one selected destination and a route stack. Selecting a destination clears the stack. Back pops a route or returns to 概览. The network panel and configuration editor hide navigation. Compose saves page state by destination or route and releases state for routes removed from the stack. [`TekitUiState`](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt) shares one busy flag across the Settings pages. [`DisplayUiState`](../../app/src/main/kotlin/app/tekit/ui/DisplayUiState.kt) owns the density controls and trial dialog. [`MaintenanceUiState`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceUiState.kt) handles update volume prompts, Companion setup feedback and removal results. Primary owns the saved state and runs the requested operations. [`FilePickerDialog`](../../app/src/main/kotlin/app/tekit/ui/FilePicker.kt) shows a dismissible prompt to rerun Bootstrap when the shared storage deployment grant is missing.

<a id="页面行为"></a>
<a id="概览与状态"></a>

## Inspect status, activate Daemon, or repair accessibility

[`OverviewScreen`](../../app/src/main/kotlin/app/tekit/ui/OverviewScreen.kt) prioritizes a stopped or failed VPN when the saved switch is on, followed by Daemon readiness and missing Main User accessibility permission. It offers VPN startup or retry for the first issue and 修复无障碍权限 for the accessibility issue. Runtime and Daemon errors appear as details.

[`StatusScreen`](../../app/src/main/kotlin/app/tekit/ui/StatusScreen.kt) shows the handshake state, session details, Main User accessibility status, and the local VPN service state. Its VPN link opens 网络 while Daemon is offline. 修复无障碍权限 calls `system.repair` through Primary when the session is ready. Primary publishes the returned permission state. 手动激活 displays the command and copies it when the user taps 打开工程模式. 停止 Daemon sends `system.stop` after confirmation.

The 自动激活 switch shows Primary's saved preference. An idle page allows turning it off while Daemon is offline. Turning it on requires a ready Primary session. Primary saves the preference, and Daemon applies the separate Main User mirror. Companion requires the enabled mirror and a fresh authorized read of the saved preference set to on before an automatic attempt, along with the other [Activation conditions](app.md#automatic-activation).

<a id="profile-status-sharing-ui"></a>

## Share or read saved preferences

In Primary, open 运行状态 → 状态共享 → 向域外共享状态 and tap 开始共享. Android forwards the read grant to Companion, which validates and accepts it on arrival. Primary shows whether sharing is inactive, pending, active, or temporarily unavailable. Pending, active, or unavailable sharing offers 撤销状态共享. A failure to start sharing or revoke access shows a toast.

Companion opens the status sharing page after accepting a standalone 开始共享 request in the foreground. The page is also available from 域外 VPN → 状态共享 → 查看域内状态. Under 域内保存的偏好 it shows 自动激活偏好 and VPN 开关偏好 as 设为开启 or 设为关闭. Without a grant, the page shows instructions for connecting from Primary. When Companion cannot access the saved values, it shows 暂时无法读取域内偏好. Companion offers 撤销状态共享 while preferences are available or temporarily unreadable.

Companion reads on resume and refreshes on a preference change or after one second. If a refresh stalls, displayed values expire after two seconds. Pausing or losing management access closes the current read session and clears the values. Companion checks the selected source and grant on refresh. Its automatic Activation path uses the same grant with the page closed. [Status sharing channel](bridge.md#profile-status-sharing)

<a id="应用页"></a>

## Install, uninstall, and manage catalogue entries

[`AppsScreen`](../../app/src/main/kotlin/app/tekit/ui/AppsScreen.kt) changes the toolbar action and row controls with the selected tab.

| Tab | Toolbar and row actions |
| --- | --- |
| 我的应用 | 安装应用 opens a file for installation in the Managed Profile. The tab lists non-system packages in that profile, excluding `app.tekit`. Primary launches apps and requests Android uninstall confirmation locally, including while Daemon is offline. [`ProfileUninstall`](../../app/src/main/kotlin/app/tekit/ui/ProfileUninstall.kt) confirms removal against the first successful package list read after Android reports success. A failed list read hides the list and offers 重试. |
| 域外应用 | 选择安装包 opens the outside install window. Each row shows the Main User installation, MDM registration, and any pending install result. 卸载 requests package removal. 删除目录 removes the MDM row and warns that the OEM service can remove an installed app when it refreshes the catalogue. Each action has its own confirmation. 常驻 edits the always-run setting. |
| 系统应用 | 更新应用列表 starts a catalogue review. [`SystemAppsScreen`](../../app/src/main/kotlin/app/tekit/ui/SystemAppsScreen.kt) shows OEM catalogue rows outside the managed package set, excluding `app.tekit`. The installed version determines which install, update, or uninstall action is offered. Incomplete rows and rows with newer installed versions have no actions. Uninstall retains the catalogue row. |

[`AppsUiState`](../../app/src/main/kotlin/app/tekit/ui/AppsUiState.kt) calls [`ManagedApps`](../../app/src/main/kotlin/app/tekit/primary/apps/ManagedApps.kt) for Main User changes. 域外应用 and 系统应用 use one shared catalogue from a ready Daemon session. A refresh clears the prior observation and a session change invalidates an outstanding read. A failed read displays the error and disables row changes until a new read succeeds. An RPC error after possible execution can produce an unconfirmed result. The next catalogue read shows the observed package and row state.

The install window retains the prepared file and split selection across Activity recreation in [`InstallViewModel`](../../app/src/main/kotlin/app/tekit/ui/InstallViewModel.kt). In the Managed Profile, Android handles any required installation confirmation. 缺少安装来源授权 prompts the user to rerun Bootstrap. Restrictions on installing apps or enabling unknown sources each have their own message.

If Android reports cancellation, the original window offers 重试. If Primary cannot confirm the outcome, including after a missing callback or mismatched package readback, the only action is 完成. A verified install offers 打开 when the app has a launch entry.

In 域外应用, 登记 MDM 目录 writes metadata. A known installed version mismatch blocks registration, and an unknown version requires explicit confirmation. After MDM 目录已登记, 返回安装包 takes the user back to the package for a separate install action. Installation requires matching catalogue metadata. An uncertain result shows 域外安装结果待核对 and offers only 关闭. Replacing an observed installed version with 常驻 enabled prompts a device restart. The Managed Profile install page warns that Android can share an app's package version across users. [`InstallScreen`](../../app/src/main/kotlin/app/tekit/ui/InstallScreen.kt) · [Installation and catalogue contracts](installation.md)

When the session is ready and settings are idle, 更新应用列表 fetches a plan through `PrimaryAppList`. [`AppListReviewState`](../../app/src/main/kotlin/app/tekit/ui/AppListReviewState.kt) checks the request and session generation. [`AppListReviewDialog`](../../app/src/main/kotlin/app/tekit/ui/AppListReviewDialog.kt) places blocked packages last and leaves their changes unchecked by default. The user can edit the blocklist and apply selected package changes. A session replacement or disconnect invalidates a pending plan or open review. A dispatched apply retains its own result and refreshes the catalogue. [MDM catalogue](mdm.md)

<a id="network-ui"></a>
<a id="网络代理面板与配置"></a>

## Control VPN and connect Companion

[`NetworkScreen`](../../app/src/main/kotlin/app/tekit/ui/NetworkScreen.kt) shows the Managed Profile's Android VPN policy, saved switch, and service state. Changing the switch or retrying startup goes through [`PrimaryVpn`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt), which saves and publishes the intended state and signals policy reconciliation. The controls work while Daemon is offline. The 关闭 Tekit VPN dialog enables confirmation after ten seconds and a connected Boot Network probe result.

Both VPN pages display local policy readiness and cross-profile session state independently of the saved switch. Each side uses [`ProfileVpnPolicy`](../../app/src/main/kotlin/app/tekit/vpn/ProfileVpnPolicy.kt) within its Android user to configure Always-on VPN and Lockdown. Android grants service authorization. The policy row reports when configuration or authorization is needed, another app owns Always-on VPN, or policy cannot be read. Primary and Companion show their local service state. Companion also shows the VPN switch reported by Primary. The disconnected page points to 连接 Companion in Primary. A connected page offers 启动 VPN when the reported switch is on, the service is stopped or failed, and policy is ready or can be reconciled locally. [VPN runtime](vpn-runtime.md)

In 网络, 连接 Companion appears when the VPN session is disconnected. [`PrimaryCompanionConnection`](../../app/src/main/kotlin/app/tekit/primary/PrimaryCompanionConnection.kt) checks Primary authority and the current session. The action reuses an active status sharing grant or starts its handoff first. Once sharing is confirmed and Primary resumes, the launcher starts the separate VPN handoff if the session still needs connecting. Primary requires a single matching Android parent-profile forwarder for each handoff. Companion validates and accepts each grant on arrival, and the combined flow returns to 网络. Cancellation or failure to complete status sharing ends the flow before the VPN handoff. A launch failure shows a snackbar and a grant acceptance failure shows a toast. A VPN handoff failure leaves any accepted status grant available for retry. The saved VPN switch keeps its value. Revoking status sharing leaves the separate VPN grant in place. [`CompanionConnectionLauncher`](../../app/src/main/kotlin/app/tekit/ui/CompanionConnectionLauncher.kt) · [Cross-profile handoff](bridge.md#cross-profile-handoff)

网络 also provides 屏蔽遥测, 本地策略, and the controller address and secret while the core is running. 获取请求来源 saves the process lookup preference and requests a reload when the core is running. 重新加载内核 is available while the core is running and no reload is in progress. [`ProxyScreen`](../../app/src/main/kotlin/app/tekit/ui/ProxyScreen.kt) shows 网络面板 in a WebView when the core is running. [`ConfigEditorScreen`](../../app/src/main/kotlin/app/tekit/ui/ConfigEditorScreen.kt) validates and atomically saves configuration in the mihomo profile directory. Saved changes take effect on reload or service startup.

<a id="设备与密度试调"></a>

## Open local admin or apply a display density trial

[`DeviceScreen`](../../app/src/main/kotlin/app/tekit/ui/DeviceScreen.kt) provides 本地管理员, 显示密度, and the settings for `usbDebugging`, `allowDocumentsUi`, and `allowBluetooth`. 本地管理员 requires a running VPN and ready Daemon. Primary starts the five-minute login window and asks Daemon to open the OEM login screen.

A density trial uses 70–150% of the baseline dpi supplied by Primary. The control requires a current baseline. Once Daemon applies the temporary density, the user has ten seconds to confirm it. Dismissing the dialog, leaving Settings, or letting the timer expire requests cancellation. A failed confirmation restores the previous value in the UI. [Display trial records and rollback](state.md#业务写入边界)

<a id="维护更新与移除"></a>

## Update tekit, set up Companion, or remove an installation

[`MaintenanceScreen`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt) shows the installed version and update result. 安装更新包 requires a ready Daemon and opens a picker for a complete `*.tar.zst` or first volume. Each volume request opens its own picker in the directory of the preceding file. The picker answers only that request. Closing Settings cancels an outstanding request and releases the waiting reader. [Self-update contract](installation.md#tekit-安装更新)

Maintenance observes Primary’s live Companion operation, including automatic setup and work that started before the page opened. While 正在设置域外 Companion or 正在移除域外 Companion is visible, Maintenance disables setup, removal, profile deletion and update submission. Starting an operation closes a pending removal confirmation or initial update picker. Diagnostics and logs remain available.

When idle, the Companion setup action requires a ready Primary session. `PENDING` shows 重试域外 Companion 设置. `MANUAL_ONLY` and `DONE` show 重新设置域外 Companion. The page waits for Primary to save `PENDING`, run setup and record the result. It reports installation and configuration separately from the live connection shown on the Network page. [Companion setup](app.md#daemon-attachment-and-companion-setup)

移除域外 Companion and 删除工作资料 require a ready Primary session and have separate confirmations and results. A change in the session generation dismisses a pending confirmation. An unconfirmed result asks the user to check Android Settings before retrying. Android can stop Primary during profile deletion before the reply arrives. [`RemovalAction`](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt) · [Removal operations](removal.md)

<a id="日志"></a>

## Read or capture logs

[`LogsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogsScreen.kt) shows a virtualized log view with source and severity filters, keywords, event markers, and a waterfall. The user can select 采集当前 or open a specific event through a content URI. [`LogSettingsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogSettingsScreen.kt) edits capture settings, boot triggers, keywords, presets, trigger windows, and buffer capacity, and can clear the buffer. Primary's product record owns the settings and filters. The pages read the shared log buffer. [Log capture and reads](app.md#primary-log-capture-and-reads)
