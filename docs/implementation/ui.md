# UX 实现

Primary (Managed Profile) 提供设置、安装和 Dock 界面。Companion (Main User) 接收主用户 Assistant 请求，经 Daemon 唤起 Primary 的 Dock。产品状态和设备操作由 [App 运行时](app.md) 提供，持久化见 [状态](state.md)。

## 界面入口与角色

| 组件 | 入口与角色行为 |
| --- | --- |
| [`MainActivity`](../../app/src/main/kotlin/app/tekit/MainActivity.kt) | 无窗口的启动器入口。Primary 打开 `SettingsActivity`。Companion 请求自动激活，再用 `ACTION_ASSIST` 和 `FLAG_ACTIVITY_NEW_TASK` 打开本侧的 `DockActivity`。其余角色结束。 |
| [`SettingsActivity`](../../app/src/main/kotlin/app/tekit/SettingsActivity.kt) | 导出的 Primary 设置入口。启用 edge-to-edge，读取 `app.tekit.installer.APP_CONFIG` 后调用 `applyInstallerConfig`，再组合 `TekitTheme { TekitApp(runtime) }`。其余角色直接结束。 |
| [`InstallActivity`](../../app/src/main/kotlin/app/tekit/InstallActivity.kt) | 导出的 APK、APKS、APKM、XAPK 查看和安装入口。Primary 检查选定文件并显示安装确认，其余角色直接结束。 |
| [`DockActivity`](../../app/src/main/kotlin/app/tekit/DockActivity.kt) | 导出的 `ASSIST` 入口。Primary 在前台应用上方展示 `DockScreen`，Companion 转发 `dock.open` 后结束，其余角色直接结束。 |

Primary 的 `SettingsActivity` 处理 `density|screenSize|smallestScreenSize|screenLayout|orientation`，软键盘使用 `adjustResize`。入口和导出配置见 [`AndroidManifest.xml`](../../app/src/main/AndroidManifest.xml)。

### Dock 与安装窗口

`DockController` 在 Primary 进程启动时预加载网格、图标和历史。Dock 通过 `DockCache` 缓存图标和缩略图，并按当前任务与历史条目修剪缓存。Dock 恢复前台时刷新数据，已在前台的 `singleTop` 窗口接受新的 `ASSIST` 时保留当前面板，被覆盖或暂停的窗口重新开始打开流程。Companion 等待 Daemon 连接与 Companion 会话通常最多 5 秒，正在 attach 时采用 60 秒上限，每 100 ms 检查，`dock.open` 只对 `UNAVAILABLE`、`DISCONNECTED`、`PERMISSION_DENIED` 在等待窗口内重试。超时或失败时转发窗口结束。修改 Assistant 入口组件时需同步 Daemon 的主用户设置目标 `app.tekit/app.tekit.DockActivity`。代码见 [Dock 目录](../../app/src/main/kotlin/app/tekit/dock) 和 [`DockScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/DockScreen.kt)。

安装窗口使用 `InstallViewModel` 跨 Activity 重建保留准备的文件。`InstallPackages.prepare` 检查源文件，页面按 `Preparing`、`Ready`、`Installing`、`Done`、`Failed` 显示流程。分包选择可以切换和重置，失败后的重试回到确认。安装完成时可打开被安装应用、打开 tekit 或关闭窗口。替换列入 `alwaysRunApps` 的应用时，完成页提示需重启设备以结束持有被替换 APK 的常驻进程。代码见 [`InstallScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/InstallScreen.kt)。

## Compose 导航与操作状态

[`TekitApp`](../../app/src/main/kotlin/app/tekit/ui/TekitApp.kt) 收集 `snapshotFlow`、`VpnController.state` 和 `kernelReload`。它持有 VPN 同意启动器、安装和更新文件选择器、多卷选择器，以及密度试调、应用列表审阅、移除失败的对话框和共用 Snackbar。VPN 同意成功后调用 `startVpn`，页面销毁时触发密度试调取消。

- 一级目的地按 `Overview`、`Apps`、`Network`、`Device`、`Maintenance` 排列。小于 600 dp 时用底部导航，否则用侧边导航。常规页面宽度上限为 720 dp，有副栏的页面从 760 dp 起可双栏，上限为 1200 dp。
- [`Navigator`](../../app/src/main/kotlin/app/tekit/ui/Navigation.kt) 保存一个目的地和路由栈。`Status`、`LocalPolicy`、`Logs`、`LogSettings` 使用常规页面，`Proxy`、`Config` 全屏并隐藏导航。选择目的地清空栈，返回弹出栈顶或返回 `Overview`。`rememberSaveableStateHolder` 按目的地或路由保存页面状态，移出栈的页面释放自身保存状态。
- [`TekitUiState`](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt) 管理 `busy`、应用页标签、目录加载与单包操作、审阅计划、密度界面状态、移除失败和分卷请求。阻塞操作运行在 `Dispatchers.IO`，页面结果发布在 Main。增加跨进程保留的用户意图时，写入带版本的 `AppState` 或采用有明确所有者的系统设置。

页面共用 [`SettingsUi.kt`](../../app/src/main/kotlin/app/tekit/ui/SettingsUi.kt) 和 [`Design.kt`](../../app/src/main/kotlin/app/tekit/ui/Design.kt) 的布局、行与对话框组件。

## 页面行为

### 概览与状态

[`OverviewScreen`](../../app/src/main/kotlin/app/tekit/ui/OverviewScreen.kt) 按 Daemon 未连接、VPN 意图已开启但服务未启动、权限不完整的顺序显示首个问题。对应的操作可启动 VPN、修复权限或进入状态页。存在 Daemon 或运行时错误时显示错误信息。

[`StatusScreen`](../../app/src/main/kotlin/app/tekit/ui/StatusScreen.kt) 显示 Daemon 会话、VPN 入口及权限状态。自动激活开关 `activation_auto` 读取 `snapshot.state.config.autoActivation`，仅在 Daemon 已连接且页面空闲时可用，通过 `updateConfig` 保存，由 Daemon 将派生配置投递至主用户镜像。状态页提供手动激活入口，停止 Daemon 则经单独确认后调用 `system.stop`。

### 我的应用与系统应用

[`AppsScreen`](../../app/src/main/kotlin/app/tekit/ui/AppsScreen.kt) 的“我的应用”页显示 `managedApps`、安装结果与 `alwaysRunApps` 标记，安装入口需要 Daemon，单包卸载还要求空闲并确认。

“系统应用”页使用 `mdm.apps` 目录，排除 `app.tekit`、受管应用和已纳入管理范围的包。每行按版本和状态提供安装、更新或确认卸载。无效行和本地版本较新的行不可操作。Daemon 已连接、没有进行中的行操作或审阅时可请求应用列表更新。审阅仅应用用户选中的 `(package, change)`，排除清单中的包默认不选且置后，清单可直接编辑保存。Daemon attach、安装、卸载和应用目录变更后刷新，代次号丢弃过期回复。代码见 [`SystemAppsScreen.kt`](../../app/src/main/kotlin/app/tekit/ui/SystemAppsScreen.kt) 和 [`AppListReviewDialog.kt`](../../app/src/main/kotlin/app/tekit/ui/AppListReviewDialog.kt)。

### 网络、代理面板与配置

[`NetworkScreen`](../../app/src/main/kotlin/app/tekit/ui/NetworkScreen.kt) 的 VPN 总开关需要 Daemon。开启走系统同意流程，关闭先确认。过滤区提供遥测开关和本地策略页，Core 运行时显示控制器地址与密钥。内核区提供代理面板、mihomo 编辑器、进程查找开关和重载。进程查找变更会保存，运行中会请求重载。重载入口在 `Running` 且未重载时可用。

[`ProxyScreen`](../../app/src/main/kotlin/app/tekit/ui/ProxyScreen.kt) 在内核运行时通过 WebView 打开面板，其余状态显示相应提示，成功重载提示 3 秒后消失。[`ConfigEditorScreen`](../../app/src/main/kotlin/app/tekit/ui/ConfigEditorScreen.kt) 使用 `MihomoConfigStore(ProfileStore.homeDir)`，提供目录树、脏状态、撤销、原子保存、创建、重命名、删除以及 `MihomoCore.validate` 验证。目录隐藏 mihomo 的 `ui/` 和缓存，保存的配置在下次内核重载或服务启动时生效。

### 设备与密度试调

[`DeviceScreen`](../../app/src/main/kotlin/app/tekit/ui/DeviceScreen.kt) 提供本地管理员入口、显示密度和 `usbDebugging`、`allowDocumentsUi`、`allowBluetooth` 开关。本地管理员入口需要运行中的 VPN 和 Daemon，打开 OEM 登录前启动五分钟窗口。密度按已测基准在 70–150% 范围调整，基准未就绪时禁用。应用新值先持久化试调，再调用 `display.try`，随后显示 10 秒确认窗口。确认失败恢复页面上原值，取消失败保留试调记录。新增生命周期入口时沿用 Daemon 处理确认或取消的契约。

### 维护、更新与移除

[`MaintenanceScreen`](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt) 显示版本、更新结果、Companion 设置、移除操作和诊断入口。更新选择器接受完整 `*.tar.zst` 或首卷，运行时请求下一卷时打开对应选择器。

Companion 设置行始终可见，Daemon 已连接且操作空闲时可用。`PENDING` 使用“重试主侧 Companion 设置”，`REMOVED` 和 `DONE` 使用“重新设置主侧 Companion”。摘要分别描述未完成、已移除、外部移除或变更的状态。三个值都走 `retryCompanionSetup`，先保存 `PENDING`，再由握手触发设置请求。新增意图值时同步维护页文案及运行时触发条件。

[`RemovalAction`](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt) 分别处理 `REMOVE_COMPANION` 和 `DELETE_MANAGED_PROFILE`，各自拥有摘要、确认文案、RPC 结果和失败列表。Daemon 未连接时两项禁用，并提示可在系统设置卸载 Companion。删除 Managed Profile 可能在返回成功后结束当前 App。参见 [移除](removal.md)。

### 日志

[`LogsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogsScreen.kt) 显示虚拟化日志、来源和级别筛选、关键字、事件标记及瀑布图，支持“采集当前”和通过内容 URI 打开某个事件。[`LogSettingsScreen`](../../app/src/main/kotlin/app/tekit/ui/LogSettingsScreen.kt) 编辑采集开关、开机触发、关键字、预设、单触发器窗口和缓冲容量，并支持清空缓冲。筛选和采集设置属于 Primary 的产品记录，页面读取共享日志缓冲。
