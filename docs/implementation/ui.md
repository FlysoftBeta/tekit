# UX 实现

Primary 在 Managed Profile 中提供设置、安装和 Dock 界面。应用页中的“域内”指该工作资料，“域外”指 Main User。Companion 接收 Main User 的 Assistant 请求，经 Daemon 唤起 Primary 的 Dock，并提供主用户 VPN 界面与状态共享入口。产品状态和设备操作由 [App 运行时](app.md) 提供，持久化见 [状态](state.md)。

## 界面入口与角色

| 组件 | 入口与角色行为 |
| --- | --- |
| [`MainActivity`](../../app/src/main/kotlin/app/tekit/MainActivity.kt) | The windowless launcher checks management authority before dispatch. Missing authority opens the local reinstall status page. Primary opens Settings. Companion requests automatic Activation and opens its Dock entry with `ACTION_ASSIST` and `FLAG_ACTIVITY_NEW_TASK`. |
| [`SettingsActivity`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt) | Primary 设置入口。外部调用需要 `android.permission.DUMP`，应用内可直接打开。首次进入时显示加载进度，`prepareSettings` 等待产品记录并处理 `app.tekit.installer.APP_CONFIG`。成功后显示设置，失败时显示错误。 |
| [`InstallActivity` 和 `OutsideInstallActivity`](../../app/src/main/kotlin/app/tekit/InstallActivity.kt) | Primary 的安装入口。前者可从外部打开 APK、APKS、APKM、XAPK 并进行域内安装，后者由应用页进入，办理域外目录登记和安装。 |
| [`DockActivity`](../../app/src/main/kotlin/app/tekit/DockActivity.kt) | 导出的 `ASSIST` 入口。Primary 在前台应用上方展示 `DockScreen`，Companion 通过 `CompanionRuntime` 转发 `dock.open` 后结束。 |
| [`MainUserVpnActivity`](../../app/src/main/kotlin/app/tekit/MainUserVpnActivity.kt) | Main User launcher entry. Shows local VPN policy, service state, session state and the switch value received from Primary. If the management check fails, it opens the Main User management status page. |
| [`CrossProfileVpnAuthorizationActivity`](../../app/src/main/kotlin/app/tekit/vpn/CrossProfileVpnAuthorizationActivity.kt) | Companion's VPN grant receiver. Checks the forwarded Intent and management authority, then accepts the grant and attempts to establish the session. |
| [`ProfileStatusSharingActivity`](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusSharingActivity.kt) | Status sharing page and status grant handoff for Primary's Network action. Primary starts sharing and Companion views saved preferences. Either side can revoke sharing. |
| [`ProfileStatusAuthorizationActivity`](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAuthorizationActivity.kt) | Companion's status sharing grant receiver. Checks the incoming single-URI read grant and current management authority before accepting it. |

Primary 的 `SettingsActivity` 处理 `density|screenSize|smallestScreenSize|screenLayout|orientation`，软键盘使用 `adjustResize`。入口和导出配置见 [`AndroidManifest.xml`](../../app/src/main/AndroidManifest.xml)。

[`ManagementGatedActivity`](../../app/src/main/kotlin/app/tekit/ui/ManagementGatedActivity.kt) checks local management authority at creation, start and resume, on a new Intent or window focus, and on owner-change broadcasts. While a Primary window is visible, it also observes [the work profile pointer](protocol.md#工作资料指针). If the pointer stops selecting the current user, Settings, install, Dock and status sharing hide their controls, close and open the [read-only reinstall page](../../app/src/main/kotlin/app/tekit/ManagementStatusActivity.kt). The check also runs just after observer registration to cover changes during startup.

Companion checks its own management authority for the Assistant entry, Main User VPN, status sharing and grant receivers. The Primary Dock opened by the Assistant path checks authority in the target profile. Grant receivers cancel in-flight acceptance when access is lost. If only the selected source changes, Companion hides the saved preferences and keeps the revocation action available. [Management requirements](app.md#管理组件声明)

### Dock 与安装窗口

[`DockController`](../../app/src/main/kotlin/app/tekit/dock/DockController.kt) loads the local app grid, icons and history when Primary starts. It builds the board for [`DockScreen`](../../app/src/main/kotlin/app/tekit/ui/DockScreen.kt) and trims the icon and thumbnail cache against current tasks and history. Resuming Dock refreshes its data. A new `ASSIST` intent leaves an already visible `singleTop` panel in place. If the window was covered or paused, it starts a fresh opening.

Primary supplies Dock with [task operations](../../app/src/main/kotlin/app/tekit/primary/PrimaryDockTasks.kt) bound to a ready Daemon session. Task cards, usage history and snapshots use that session. Losing the connection makes recent tasks unavailable. The local app grid stays usable.

Companion requests the fixed Primary Dock through `dock.open`. It checks every 100 ms for up to 5 seconds, or 60 seconds during a Daemon attachment. Only `UNAVAILABLE`, `DISCONNECTED` and `PERMISSION_DENIED` are retryable within that window. The forwarding window closes on failure or timeout. The Main User Assistant component configured by Daemon must match `app.tekit/app.tekit.DockActivity`.

安装窗口使用 [`InstallViewModel`](../../app/src/main/kotlin/app/tekit/ui/InstallViewModel.kt) 跨 Activity 重建保留准备的文件。`InstallPackages.prepare` 检查源文件，分包选择可以切换和重置。域内安装在 Android 要求时打开系统确认窗口，完成后可打开已安装应用。域外窗口分别显示登记确认、登记结果和安装结果。登记遇到域外安装版本未知时另行确认，观测到版本冲突时拒绝登记。域外安装替换已知版本且应用列入 `alwaysRunApps` 时，完成页提示重启设备。两侧版本信息分别显示，并提示 Android 可能在用户之间共享同包名应用的版本。代码见 [`InstallScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/InstallScreen.kt)，操作契约见 [安装更新](installation.md)。

域内安装因缺少安装来源授权失败时，安装页提示重新运行 Bootstrap。工作资料禁止安装应用或禁止启用未知来源时，安装页说明对应的策略限制。Android 返回成功但无法核实包名和版本时，安装页提示结果无法确认，只提供关闭操作。

## Compose 导航与操作状态

[`TekitApp`](../../app/src/main/kotlin/app/tekit/ui/TekitApp.kt) observes the product snapshot, VPN service, kernel reload and cross-profile session through `PrimaryRuntime`. It supplies the current values to Network and the proxy panel and sends VPN commands to Primary. It also hosts the file pickers, volume selector, display trial, app list review, removal errors and shared snackbar. Leaving the UI cancels an outstanding display trial.

[`FilePickerDialog`](../../app/src/main/kotlin/app/tekit/ui/FilePicker.kt) 在缺少读取共享存储的部署授权时，显示可关闭的 Bootstrap 重装提示。

- 一级目的地按 `Overview`、`Apps`、`Network`、`Device`、`Maintenance` 排列。小于 600 dp 时用底部导航，否则用侧边导航。常规页面宽度上限为 720 dp，有副栏的页面从 760 dp 起可双栏，上限为 1200 dp。
- [`Navigator`](../../app/src/main/kotlin/app/tekit/ui/Navigation.kt) 保存一个目的地和路由栈。`Status`、`LocalPolicy`、`Logs`、`LogSettings` 使用常规页面，`Proxy`、`Config` 全屏并隐藏导航。选择目的地清空栈，返回弹出栈顶或返回 `Overview`。`rememberSaveableStateHolder` 按目的地或路由保存页面状态，移出栈的页面释放自身保存状态。
- [`TekitUiState`](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt) owns the shared settings busy flag, display trials, removal errors and requests for update volumes. Blocking work runs on `Dispatchers.IO`. UI results return to the main thread.
- [`AppsUiState`](../../app/src/main/kotlin/app/tekit/ui/AppsUiState.kt) owns tab selection, the displayed catalogue and row actions. It calls `ManagedApps` for Main User operations. A session change clears the catalogue and invalidates pending reads. My Apps reads the Managed Profile directly.
- [`AppListReviewState`](../../app/src/main/kotlin/app/tekit/ui/AppListReviewState.kt) owns the pending MDM list request and review dialog. It calls `PrimaryAppList` to plan and apply changes. It checks the request identity and live Daemon generation before accepting a plan. Applying changes refreshes the catalogue. Both Apps owners use the same settings busy flag.

页面共用 [`SettingsUi.kt`](../../app/src/main/kotlin/app/tekit/ui/SettingsUi.kt) 和 [`Design.kt`](../../app/src/main/kotlin/app/tekit/ui/Design.kt) 的布局、行与对话框组件。

## 页面行为

### 概览与状态

VPN 开关已开启且服务已停止或启动失败时，[`OverviewScreen`](../../app/src/main/kotlin/app/tekit/ui/OverviewScreen.kt) 优先显示 VPN 问题，提供启动或重试操作，并显示启动失败的原因。Daemon 未就绪时在主卡片或状态页入口标明，入口可用于激活。Daemon 就绪且无待处理的 VPN 问题时，缺少无障碍权限会显示修复操作。存在 Daemon 或运行时错误时显示错误信息。

[`StatusScreen`](../../app/src/main/kotlin/app/tekit/ui/StatusScreen.kt) shows whether Daemon is awaiting handshake, ready or failed to complete the handshake. The permissions section shows Main User accessibility status and offers repair when the Daemon session is ready. The VPN section reads local service status from `VpnController` and opens the Network page even while Daemon is offline.

The automatic Activation switch, `activation_auto`, displays `snapshot.state.config.autoActivation`. When the page is idle, users can turn it off even while Daemon is unavailable. Turning it on requires a ready Primary session. Primary saves the preference in its product record, and Daemon applies the Main User mirror separately. The status page also offers a separate manual Activation entry and calls `system.stop` after confirmation.

<a id="profile-status-sharing-ui"></a>

### Status sharing

On Primary's status page, open “向域外共享状态” under “状态共享”. Tap “开始共享” to hand the grant to Android for forwarding to Companion. Companion validates and accepts the forwarded grant when it arrives. Primary shows whether sharing is inactive, pending, active or temporarily unavailable. While a grant is pending, active or temporarily unavailable, Primary offers “撤销状态共享”. Status sharing and the VPN grant can be revoked independently.

After accepting a grant started with “开始共享”, Companion opens the status sharing page when the receiver is in the foreground. The same page is available through “查看域内状态” under “状态共享” on the Main User VPN page. A successful read shows “自动激活偏好” and “VPN 开关偏好” under “域内保存的偏好”. Each value reads “设为开启” or “设为关闭”. Without a grant, the page explains how to start sharing from Primary. When a granted read fails, it shows “暂时无法读取域内偏好”. Companion offers “撤销状态共享” when preferences are available or temporarily unreadable. The Main User VPN page shows actual VPN operation. Automatic Activation requires the enabled Main User mirror, a fresh authorized read of the saved preference set to on and the other startup conditions. The read uses the existing grant and works with the page closed.

The status sharing page reads immediately on resume. While visible, Companion reuses the read-only Binder and refreshes on a preference change notification or after one second. The two-second display timeout hides values if a read stalls. Pausing the page, changing the grant or losing management access clears the displayed values and stops the current refresh session. A toast reports grant or revocation failures. [Status sharing channel](bridge.md#profile-status-sharing)

<a id="应用页"></a>

### Apps

[`AppsScreen`](../../app/src/main/kotlin/app/tekit/ui/AppsScreen.kt) changes the toolbar actions with the selected tab.

- **My Apps (我的应用)** lists non-system packages in the Managed Profile except `app.tekit`. Primary can open a package file, launch an app or request an uninstall while Daemon is offline. After Android confirms an uninstall, [`ProfileUninstall`](../../app/src/main/kotlin/app/tekit/ui/ProfileUninstall.kt) checks the target package against the first successful list read. A failed read hides the list and offers a retry. Later refreshes preserve the outcome of that uninstall.
- **Outside Apps (域外应用)** shows the Main User installation, MDM registration and any unconfirmed install separately. File actions let the user register an entry or install a package. Uninstalling a package and deleting an entry have separate confirmations. The latter warns that an OEM catalogue refresh can remove the package. This tab also manages the always-run setting.
- **System Apps (系统应用)** lists `mdm.apps` entries outside the [managed package set](mdm.md) and excludes `app.tekit`. [SystemAppsScreen](../../app/src/main/kotlin/app/tekit/ui/SystemAppsScreen.kt) offers install, update or uninstall based on the installed version. Invalid rows and packages ahead of the catalogue version have no actions. If an RPC may have taken effect, the message says the outcome is unconfirmed. The refreshed catalogue shows the observed package state.

Outside Apps and System Apps require Daemon and share one catalogue read. Primary refreshes it when the session becomes ready and after package or catalogue operations. Refreshing clears the previous list. A failed read shows the error and disables row actions. Only the latest read from the current session can populate the list.

The user can fetch a system app list when the session is ready and no row operation or review is active. [AppListReviewDialog](../../app/src/main/kotlin/app/tekit/ui/AppListReviewDialog.kt) puts blocked packages last and leaves them unchecked. The user can edit the blocklist and apply selected `(package, change)` pairs. A disconnect or session replacement cancels a pending fetch, closes an open review and prompts the user to fetch a new plan. An apply request already sent keeps its own result.

<a id="network-ui"></a>

### 网络、代理面板与配置

[`NetworkScreen`](../../app/src/main/kotlin/app/tekit/ui/NetworkScreen.kt) shows the Managed Profile's Android VPN policy, saved VPN switch and service state. Status, enable, retry and disable are available while Daemon is offline. The disable confirmation requires the ten-second countdown to finish and the boot network probe to report a connection. Each side uses its own management authority to configure Always-on VPN and Lockdown, and Android grants VPN permission.

Primary's Network page shows “连接 Companion” only while the cross-profile VPN session is disconnected. Its description explains that the action shares the saved automatic Activation and VPN preferences and connects Main User VPN forwarding and connection owner lookup. Grant handoffs start from this action. Tapping it starts the status sharing handoff first or reuses an active grant, then starts the separate VPN handoff. Android may show a chooser. Companion accepts the grants without a second approval in tekit, and the flow returns to Primary's Network page. The saved VPN switch keeps its current value. [Cross-profile handoff](bridge.md#cross-profile-handoff)

Both pages show the VPN session state, including when the switch is off. The Main User VPN page points to “连接 Companion” while disconnected. It offers a startup retry when the session is connected, the switch is on and local policy permits startup. [VPN runtime](vpn-runtime.md)

过滤区提供遥测开关和本地策略页，Core 运行时显示控制器地址与密钥。内核区提供代理面板、mihomo 编辑器、进程查找开关和重载。进程查找变更会保存，运行中会请求重载。重载入口在 `Running` 且未重载时可用。

[`ProxyScreen`](../../app/src/main/kotlin/app/tekit/ui/ProxyScreen.kt) 在内核运行时通过 WebView 打开面板，其余状态显示相应提示，成功重载提示 3 秒后消失。[`ConfigEditorScreen`](../../app/src/main/kotlin/app/tekit/ui/ConfigEditorScreen.kt) 使用 `MihomoConfigStore(ProfileStore.homeDir)`，提供目录树、脏状态、撤销、原子保存、创建、重命名、删除以及 `MihomoCore.validate` 验证。目录隐藏 mihomo 的 `ui/` 和缓存，保存的配置在下次内核重载或服务启动时生效。

### 设备与密度试调

[`DeviceScreen`](../../app/src/main/kotlin/app/tekit/ui/DeviceScreen.kt) 提供本地管理员入口、显示密度和 `usbDebugging`、`allowDocumentsUi`、`allowBluetooth` 开关。本地管理员入口需要运行中的 VPN 和 Daemon，打开 OEM 登录前启动五分钟窗口。

页面根据 Primary 提供的基准，在 70–150% 范围内把百分比换算成目标密度。基准未就绪时禁用试调。Daemon 应用临时密度后，页面显示 10 秒确认窗口。确认或取消处理期间，页面禁用下一次提交。确认失败时恢复页面上的原值。试调记录和设备回滚规则见[业务写入边界](state.md#业务写入边界)。

### 维护、更新与移除

[`MaintenanceScreen`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt) 显示版本、更新结果、Companion 设置、移除操作和诊断入口。更新选择器接受完整 `*.tar.zst` 或首卷，运行时请求下一卷时打开对应选择器。

The Companion setup action is available when the Binder is attached and the page is idle, including after a failed handshake. `PENDING` shows “重试域外 Companion 设置”. `MANUAL_ONLY` and `DONE` show “重新设置域外 Companion”. The manual-only summary indicates that automatic setup is disabled. Each action calls `retryCompanionSetup`, which saves `PENDING` and requests setup through the handshake.

[`RemovalAction`](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt) defines separate warnings and confirmations for removing Companion and deleting the work profile. The controls require a ready Primary session and an idle page. If the session disconnects or its generation changes, the page dismisses the pending confirmation. Each action reports its own result. When the outcome is uncertain, the page asks the user to check Android settings before retrying. Android may stop Primary during profile deletion before a reply arrives. See [removal](removal.md).

### 日志

[`LogsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogsScreen.kt) 显示虚拟化日志、来源和级别筛选、关键字、事件标记及瀑布图，支持“采集当前”和通过内容 URI 打开某个事件。[`LogSettingsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogSettingsScreen.kt) 编辑采集开关、开机触发、关键字、预设、单触发器窗口和缓冲容量，并支持清空缓冲。筛选和采集设置属于 Primary 的产品记录，页面读取共享日志缓冲。
