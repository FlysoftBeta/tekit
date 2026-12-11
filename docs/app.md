# App

App 是 Jetpack Compose 单 Activity 应用，minSdk 28，targetSdk 37。App 是运行期状态的 source of truth：配置、tekit 安装的 App 清单、mihomo profile 都在 App 的 device-protected storage；OEM 登录态不落盘，由 teksystemd 按需现场读取。

## 入口与启动

- 没有 launcher 图标；`MainActivity` 只保留 APK `ACTION_VIEW`。
- `AssistantActivity` 注册 `android.intent.action.ASSIST`。
- App 声明 `directBootAware`；任何后台入口（含 `BootReceiver` 收到 `BOOT_COMPLETED`）创建进程都经过 `TekitApplication.onCreate`，在那里武装两条后台轨道，各自**等用户解锁**（`UserManager.isUserUnlocked`，未解锁则等 `ACTION_USER_UNLOCKED`）：`StartupCoordinator` 按权限状态启动 VPN（不受激活门禁）；`ActivationMonitor` 事件驱动地自动激活 daemon，门禁与"本进程连过就不自动重拉"见 [激活链路](assistant.md#app-侧自动激活策略)。GeckoView 的子进程（`app.tekit:gpu…`、`:tab…`、`:crashhelper…`）也会创建 `TekitApplication`，`onCreate` 按 `Application.getProcessName()` 只在主进程启动 `ProductRuntime` 与两条后台轨道：子进程连不到 teksystemd，否则会在探测到没有 daemon 持有实例锁后驱动工程模式。
- `TekitVpnService` 也是 directBootAware，但任何激活/VPN/权限流程都不在解锁前执行。
- App 进程启动时 `ProductRuntime` 读取 device-protected 的 App 状态；OEM 登录态只在更新系统应用时现场拉取。

## 权限与运行状态

冷启动时四项权限不满足就强制显示权限页，不能进入主界面：

1. 无障碍服务 `app.tekit/app.tekit.EngineerModeActivationService` 已启用；
2. AppOps `ACTIVATE_VPN` 为 allow；
3. Always-on VPN 包是 `app.tekit`；
4. Always-on VPN lockdown 已开启。

teksystemd 已连接时以它的 `systemd.permissions` 快照为准；未连接时 App 自己读取。Android 12 起应用读不到隐藏的 `Settings.Secure` 键（`always_on_vpn_app`），这类项显示“App 无法读取，等 Daemon 确认”，不挡住权限页，只有确知未满足的项才挡。

进入主界面后，权限变化不会把界面踢回权限页。状态页最上面是“运行状态”卡：

- **工作中**：四项权限满足、Daemon 已连接、rootd 存在、VPN 为 Starting/Running。此时只显示这一张卡。
- **状态异常**：其余情况。卡内只写“状态异常”，下面是系统设置式的分段列表（`SegmentedListItem`），三个分区：
  - “系统权限”：四项权限逐行显示，已满足的写“已完成”，未满足的提供打开对应系统设置的按钮；
  - “激活 Daemon”：Daemon 状态行（已连接/部分组件未运行/未连接）；未连接时追加自动激活（“激活”按钮，无障碍服务未启用时不可用，激活进度与失败原因显示在这一行）与手动启动（工程模式命令、“复制”与“打开工程模式”按钮）；
  - “VPN”：状态与失败原因，Stopped/Failed 时可启动。

权限页与系统页使用同一套分段列表。

状态全部自动更新，没有手动刷新：权限每 5 秒重查，期间调用 `systemd.repairPermissions`（限频），Daemon 与 VPN 状态随连接与服务状态变化。App 界面里不出现内部进程名，统一称 Daemon。

权限守卫由 teksystemd 每 10 秒轮询补齐，同时把 `vpn` 加进 SystemUI 的 `Settings.Secure` `icon_blacklist` 以隐藏状态栏 VPN 图标（设置不存在时先补上 SystemUI 默认的 `rotate,headset`；这一项不属于四项权限，不进权限页）；App 被 force-stop 后无障碍服务会被系统移除，轮询在下一次检查时恢复（≤10 秒）。guard 不使用 `registerReceiver`：teksystemd 的 system Context 不是经 AMS 注册的应用进程，Android 9 上注册接收器会抛 `SecurityException`。

所有权限写入都由 teksystemd 完成（system UID + hidden API），App 不直接写 Settings。

## 导航

主界面按领域分四栏：

| 栏 | 内容 | 顶栏动作 |
| --- | --- | --- |
| 状态 | 运行状态；异常时追加系统权限、激活 Daemon、VPN 卡片 | — |
| 应用 | tekit 安装的应用列表 | 图标按钮“更新系统应用”、“安装应用”（FilePicker 选本地 APK 或 bundle，确认对话框后安装），长按或悬停显示名称；Daemon 未连接时隐藏 |
| 网络 | metacubexd | 编辑配置；“重新加载内核”只在 VPN Running 时显示 |
| 系统 | 网络、应用、高级系统设置、激活、更新与卸载五个分区 | — |

- 竖屏：底部 `NavigationBar`；横屏：Material3 `NavigationRail` 固定在最左边，内容区在右侧。
- 系统栏透明（edge-to-edge）：内容按系统栏 inset 留白，`NavigationBar` / `NavigationRail` 的容器背景延伸到状态栏与系统导航栏下方。
- 全屏详情有两个：配置编辑器（网络页）与受管理的应用（系统页）。横屏时显示在内容区、导航栏保留；竖屏时占满屏幕。每个详情自带顶栏与返回处理，配置编辑器另有未保存确认；切换栏目会关闭详情。
- 系统页的开关编辑同一份 `AppConfig`（`ConfigViewModel`，每个 Activity 一个实例），修改后自动保存到 `AppState.config`（400 ms 合并连续输入），保存失败显示在页面顶部。
- 当前状态下读不到的信息和用不了的功能直接隐藏（例如 Daemon 未连接时的安装、卸载、缩放倍数、安装更新包）；只存进 `AppConfig` 的开关不依赖 Daemon，始终可用；遥测与本地策略开关和配置编辑不依赖 VPN。

各栏不提供 VPN、always-on 等内部状态的编辑入口；网络页只编辑 mihomo 配置并重载内核，网络相关开关在系统页的“网络”分区。

## 应用列表

应用页只列出 App 自己维护的 tekit 安装清单（`AppState.managedApps`，包名列表），**不扫描系统里其他已安装应用**，也不列 `app.tekit` 自己。名称、图标和版本对这些包查询 PackageManager。

列表是紧凑的一行一个应用：图标、名称、版本（`versionName (versionCode)`）；Daemon 已连接时行尾有红色“卸载”，进行中的包显示进度。安装、卸载、更新系统应用的结果显示在列表顶部的消息条里，直到用户关闭。

`managedApps` 在 `ON_RESUME`、清单变化、安装/卸载完成后按 PackageManager 校正：`NameNotFoundException` 的包从清单中删除并持久化，其他入口卸载造成的 hanging 条目不会保留。正在安装/卸载的包跳过校正。

安装（顶栏“安装应用”或 `ACTION_VIEW`）。FilePicker 列出 `.apk`、`.apks`、`.xapk`、`.apkm`；`ACTION_VIEW` 接受 `application/vnd.android.package-archive`、`application/xapk-package-archive`、`application/vnd.apkm`、`application/vnd.android.apks`。格式按内容判断，不看扩展名：

1. 选中的文件复制到 `cache/local-apk/<临时目录>/`（`LocalApkStager`）。zip 根目录有 `AndroidManifest.xml` 的是普通 APK；否则当作 bundle：解出其中所有 `.apk`（跳过 bundletool 的 `standalones/`），用 `ApkManifest` 读每个 APK 的二进制清单的 `package` 与 `split`，必须恰好有一个基础 APK（没有 `split`），其余 split 的包名必须与它相同。xapk 里的 OBB 等其他文件不安装。基础 APK 再经 `getPackageArchiveInfo` 解析名称、图标、版本与签名，无签名直接报错；
2. 弹出安装对话框（`LocalInstallDialog`）：读取中显示进度；读完显示图标、名称、包名、`已装版本 ▸ 新版本`（不同时新版本用主题色）、所选文件总大小，以及“新安装 / 升级 / 降级 / 相同”标签；主按钮对应“安装 / 更新 / 降级安装 / 重新安装”，下方“取消”。bundle 另列出 split 勾选列表（名称、类型、大小），默认勾选（`SplitDefaults`）：`config.<abi>` 只选 `Build.SUPPORTED_ABIS` 中最优先的一个，`config.<density>` 只选最接近设备 `densityDpi` 的一个（相等时取高的），`config.<语言>` 选用户语言列表里的语言，其他 split（功能 split、`config.night` 等）全选。“已装版本”查 PackageManager，不限于托管清单。取消或安装结束后删除临时目录；
3. 确认后、调 `mdmInstall` 之前：包名写入 `AppState.mdmScope`，同时记一条 `installClaims`（包名、目标 versionCode、开始时间）并持久化（改库前落盘，崩溃后由启动 reconcile 处理），再放进进程内 `PendingInstalls`（桌面隐藏）；
4. 基础 APK 复制到 `/sdcard/Android/data/app.tekit/files/tekit/<md5>.apk`，所选 split 复制为同目录的 `<md5>.split<N>.apk`（`<md5>` 是基础 APK 的 MD5），调 `systemd.mdmInstall`（载荷 = 该包的 `MdmApp` 行 + APK 路径列表，基础 APK 在前；行的 `SIZE` 是所选文件总大小）：teksystemd 经 provider 写 mdmservice 该行（借用 `NAME`/`ICON`/`TYPE`）→ 把该包加入 `install_whitelist`（`Settings.Global`）→ 发 MDM 白名单刷新广播并固定等待 2s → 以系统 UID 开 `PackageInstaller` 会话（installer=`com.android.packageinstaller`），把每个 APK 依次写入同一会话（`base.apk`、`split<N>.apk`）并 commit，结果经本地 `IIntentSender` 读回、再确认 `PackageManager` 版本，**超时 5 分钟**；
5. 成功后 `managedApps` 加入该包并删除它的 claim，`PendingInstalls` 移除该包。错误码表示可能已执行（回复丢失）而 PackageManager 已经报告目标版本或更高时，同样按成功处理；
6. 确定没有执行的失败删除 claim；其他失败不删行也不删 claim：超时的安装仍可能迟到完成，删行会连整机白名单条目一起删掉，该包留在 `scope` 由之后的启动 reconcile 处理。

临时文件与公开副本在安装结束（成功或失败）后立即删除，不留副本；同包名已托管时沿用已安装的名称。安装进行中对话框保持打开、按钮禁用，结束后关闭，结果显示在列表顶部的消息条。行里的 `DOWNLOAD_URL` 是编译进包的占位地址，安装不经过下载。

卸载（行尾“卸载”，确认后）：

1. `systemd.uninstall` 由 teksystemd 通过 PackageManager 删除包，之后广播 `MdmRefeshServiceData`；
2. `systemd.mdmRemove` 从应用目录删除记录（单包 applydelta）；
3. `managedApps`、`mdmScope` 与 `installClaims` 移除该包。

先卸包再删行：留下没有包的行无害，留下没有行的包则不再受 OEM 商店管理。任何一步失败都停在原处，包仍在 `managedApps` 里，可以再次卸载。

安装、卸载、启动 reconcile、应用列表同步与 `managedApps` 校正都由 `ManagedApps` 在 App 的协程作用域里逐个执行：它们都改托管集合、MDM scope 与 OEM 行，所以不并发；离开页面只停止等待结果，不取消操作。同一个包已有安装或卸载在排队或执行时，新的操作直接拒绝。

启动 reconcile：App 每次启动、daemon 与 rootd 就绪后执行一次（见 [MDM](mdm.md#安装卸载与-reconcile)）。先处理 `installClaims`：已安装版本不低于 claim 的包直接加入 `managedApps`（安装迟到完成或回复丢失），开始超过 10 分钟的 claim 丢弃；剩下的 claim 是 teksystemd 里可能仍在执行的安装。然后调 `systemd.mdmReconcile(scope, managed)`，`scope` 不含剩下的 claim，把应用目录里 `scope` 内已不在 `managedApps` 的行删掉、重断言 tekit self，最后把 `mdmScope` 收敛为 `managedApps` ∪ 剩下的 claim。

`SystemdConnection` 的 RPC 都经 oneway 的 `callAsync` 发出，用 `suspendCancellableCoroutine` 等回调帧；daemon 实例的 binder 死亡时等待中的调用以 `DISCONNECTED` 失败，协程取消只是不再等结果。

`ProductRuntime` 对每个 teksystemd 实例执行一条流水线（`SystemdConnection` 给每次 attach 编一个递增的实例号，自更新交接时新实例在旧实例退出前 attach，即使连接状态没有出现断开也按新实例重跑）：没有配置时采纳部署配置 → 重断言 USB 调试 → 采纳显示密度基准 → 重试尚未完成的一次性任务（部署交接、启动 reconcile），每 5 秒一轮，直到全部完成；断开连接或出现新实例即取消并重新开始；一次性任务只在进程内做一次，换实例后继续未完成的部分。`DockController` 同样按实例刷新任务板。

## 桌面隐藏

tekit 安装的 App 和 tekit 自身不出现在 OEM 桌面：

- appnetwork 的 MITM 在 `api.changyan.com` 的 `POST /mdm/getHidingApps`，以及 `xktptapi.changyan.com` 的 `POST /mdm/getHidingApps`、`POST /smdm/getHidingApps` 响应返回前，把包名注入 `level` 最大的 `AppHideModel`（`hidingFlag=1`、`appName=""`）；`data` 为空时新建 `level: 0` 的模型。xktptapi 的条目不带 `class`。
- 注入的包名是 `AppState.managedApps`、进程内 `PendingInstalls` 和 `app.tekit`。`PendingInstalls` 在安装调用发出前加入，`managedApps` 持久化后移除，覆盖 OEM 客户端在 package-added 时发起的请求。
- 隐藏只依赖这次响应重写；launcher 数据库与登录态都不参与。VPN/MITM 未运行时响应原样通过。

## 更新系统应用

应用页顶栏的“更新系统应用”按钮：

1. App 调 `systemd.iflyLogin` 拉取登录态；没有有效登录态时直接显示错误（无法构造 MDM 请求）；登录文件不是预期形状的 JSON 时 teksystemd 返回 `PROTOCOL` 与解析原因。App 状态（`managedApps`）尚未加载时同样直接显示错误。
2. App 用编译进来的 OEM SDK 凭据与登录态构造 `queryApplicationByConditionV7`（参数 JSON、业务 `sign`/`timeStamp`、`S-Auth-*` 头；不带 `packageNames`，它是服务端过滤条件），以 `PassthroughRequest` 帧发给 App 进程内的专用 passthrough 端口：
   - 有 bootnetwork：经其 WebSocket `passthrough` 取真实源站响应；
   - 没有 bootnetwork：网络模块直连源站；
   - bootnetwork 存在但转发失败：显示错误，不回退直连。
3. 解析 `list`/`dataList`，归一化成 `AppListPayload`，空/重复包名丢弃并计数；`keepPackages` 填 `managedApps` ∪ `mdmScope`（已写行但尚未托管的安装也算），daemon 不删除这些包的 MDM 行。点“应用所选”时 App 再取一次当前的集合写进重新传入的列表，预览之后才开始的安装也保留。
4. gzip 后经管道以文件描述符传给 daemon（`ISystemdService.appListPlan`，oneway 加回调，不持租约），返回按包名的变更条目（新增/更新/删除、版本变化），此时不写库。
5. 确认对话框按新增/更新/删除分组列出条目（名称与版本，不显示涉及哪个库），更新条目下列出变化的 NAME / VERSION_CODE（`字段: 旧值 → 新值`），不在黑名单（`appListBlocklist`）里的包的条目默认勾选；黑名单包的条目排在最后的“黑名单”区，默认不勾选，也可以手动勾选本次应用。可全选/全不选。
6. 按钮从左到右是“管理黑名单”“取消”“应用所选”。“管理黑名单”打开子对话框，列出本次条目涉及的包与已在黑名单的包，勾选即在黑名单；点“保存”立即写入 `AppState`，主对话框随之把新加入黑名单的包的条目移到最后并取消勾选，移出黑名单的包的条目移回原组并勾选。
7. 点“应用所选”以 `ISystemdService.appListApply` 再次传入同一份列表与所选条目；daemon 持租约、按当前目录内容重算计划，只写所选条目，tekit 自己的行总是写入。结果消息只显示新增/更新/删除条数；同步行数与目录行数只写日志，丢弃数在计划时写日志。点“取消”不写库，daemon 没有待丢弃的状态。
8. 没有任何变更时不弹对话框，直接提交（只重新断言 tekit 自己的行并广播刷新）。

该按钮只更新 mdmservice 的应用目录，不改变 App 的 `managedApps`。OEM 客户端自己发起的 V7 仍被 device network 的 MITM 403 拒绝，因此不需要等它先发起查询。

## 系统页

系统设置式的紧凑行，分五个分区；需要 Daemon 的行在未连接时隐藏。

- **网络**
  - “获取请求来源”开关：保存为 `AppConfig.findProcess`（默认 `false`）。开启后 mihomo 的 PROCESS-NAME 规则能按应用匹配；关闭时内核以 `find-process-mode: off` 运行，不查询连接所属应用。切换后若 VPN 在运行，自动触发一次内核重载。实现见 [网络页](proxy.md#请求来源)。
  - “禁用 VPN 授权对话框”开关：保存为 `AppConfig.blockVpnConsent`（默认 `true`），经 `systemd.setPolicy` 推送。开启时 teksystemd 禁用系统 VPN 授权对话框 `com.android.vpndialogs/.ConfirmDialog`，其他应用无法弹出 VPN 授权请求；关闭时把该组件恢复为默认状态。
- **应用**
  - “受管理的应用”（说明：将应用强行移入或移除 tekit 应用列表）：打开详情页，列出已安装的非系统应用与已受管理的应用（不含 tekit 自身），受管理的排在前面。勾选经 `ManagedApps.setManaged` 串行执行：移入时加入 `managedApps` 与 `mdmScope`，移除时从 `managedApps`、`mdmScope` 与 `installClaims` 删除；不写、不删 OEM MDM 行，行由启动 reconcile 按新的归属处理。用于跨大版本升级或 tekit 状态损坏后，让应用列表与设备实际重新一致。
  - “始终运行的应用”（说明：让所选应用常驻后台，不被系统清理）：打开详情页，列出已安装的受管理应用，勾选保存为 `AppConfig.alwaysRunApps`；只有受管理的应用可选。应用被卸载或移出受管理集合时，`ManagedApps` 在同一次状态更新里把它从 `alwaysRunApps` 删除。变化经 `systemd.setPolicy` 推送，由 teksystemd 写入 `persistent_app_white_list`（tekit 自身始终在列表中）。
- **高级系统设置**
  - “USB 调试”开关：保存为 `AppConfig.usbDebugging`，不依赖 Daemon。App 在 daemon 连接后与开关变化时经 `systemd.setPolicy` 推送 `DevicePolicy`，由 teksystemd 把 MDM 的 helper 设备策略与 `adb_enabled` 对齐；设备侧行为见 [MDM](mdm.md#usb-调试adb)。
  - “缩放倍数”（Daemon 已连接且有基准时显示）：行内显示当前缩放百分比 + 滑块，70%–150%，步进 5%，100% 是设备默认值；百分比与 Windows 的缩放比例同向：越大界面越大、最小宽度越小，目标密度 = 基准密度 × 百分比 / 100。标题旁的切换按钮在百分比与最小宽度（dp）两种显示之间切换，只影响显示。当前值直接由系统密度算出，App 只保存基准 `AppState.displayBaseDensity`。
    - 基准由 teksystemd 测量：每次安装 tekit 之前（tekboot 与自更新）执行等同 `wm density reset` 的重置，读出密度，再恢复原来的覆盖值。结果留在该进程内存里，App 连上后用 `systemd.displayBaseline` 取走保存；App 从未存过基准时让 teksystemd 当场测量。
    - 松手后调 `systemd.displayTry` 试用新密度，弹出 10 秒倒计时对话框：“确认”（`systemd.displayConfirm`）保留，点空白处或返回键（`systemd.displayCancel`）立即恢复，超时自动恢复。试用与超时归 teksystemd（`DisplayDensity`），App 界面不可用或进程退出时也会恢复；倒计时只是显示。保留的值由系统窗口管理器持久化，等于设备默认密度时清除覆盖。
  - “收集日志”（说明：在后台记录系统运行日志，出现问题时保存下来）：打开详情页，实现见 [日志收集](architecture.md#日志收集)。设置保存为 `AppConfig.logCollect`，不依赖 Daemon，Daemon 连接后随 `systemd.setPolicy` 推送。详情页分三组；界面上 logcat 叫“系统日志”、dmesg 叫“内核日志”：
    - 收集选项：“持续记录”开关（`enabled`）；开启且 Daemon 已连接时另有“立刻保存”（`systemd.logTriggerNow`）。
    - 触发器（只在“持续记录”开启时显示）：“启动时触发”开关（`bootTrigger`）、“关键词”、“延长记录时长”（关闭 / 30 秒 / 2 分钟 / 5 分钟，`postTriggerSeconds`）。“关键词”打开对话框：上方是 4 个预置项（应用被强行停止、应用崩溃、应用被启动或唤醒、应用安装或卸载，默认不勾选，保存为 `presets`，只能勾选不能删除），下方是自定义关键词的添加与移除（`keywords`）；行内说明列出已启用的项。
    - 已保存的日志（始终显示）：“保留天数”（1 / 3 / 7 / 30，`retentionDays`）；Daemon 已连接时另有“清空”（确认后 `systemd.logClear`）与列表（`systemd.logList`，最新在前）：每行显示时间、原因与两种日志的大小，窗口未结束的条目标注“仍在记录”；点击进入查看页（`LogCollectViewModel` 经 `logOpen` 读取，默认系统日志，可切到内核日志，只显示最后 20000 行），行尾与查看页顶栏都能删除（`systemd.logDelete`）。
  - “屏蔽遥测”开关：保存为 `AppConfig.blockTelemetry`（默认 `true`）。开启时 MITM 对违规记录（`insertViolationRecord`、`uploadViolationV4`）与 dcp 上传（`dcp-upload/upload`）直接空成功，不发往服务器。
  - “使用本地策略”开关：保存为 `AppConfig.useLocalPolicy`（默认 `true`）。开启时 MITM 用 `assets/mock` 的固定响应替换服务器的策略与网址名单；开关打开时行尾多一个展开按钮（默认收起，只记在界面状态里），展开后其下缩进显示 5 个子开关，保存为 `AppConfig.localPolicy` 的同名字段（默认 `true`）：教师管控数据（`teaManage`）、用户策略（`userStrategy`）、设备策略（`devStrategy`）、网址黑白名单（`wobSite`）、应用网址名单（`appSite`）。关闭的接口不匹配路由，请求直接发往服务器；切换后即时生效（MITM 每次请求重读配置）。
  - “打开本机管理”（说明：无需联网验证即可登录本机管理；登录一次或 5 分钟后恢复正常）：不依赖 Daemon。先调 `LocalAdminController.activate()` 让 `sendMessageV3`、`checkCodeV3` 本地返回成功并开始 5 分钟计时，再启动 OEM 管理端 `com.iflytek.mdmadmin.ui.LoginActivity`：Daemon 已连接时经 `systemd.startActivity`，未连接或失败时由 App 直接 `startActivity`；两者都失败时在页面顶部显示错误。`checkCodeV3` 被响应或计时结束后路由恢复透传。
  - “允许文件应用”开关：保存为 `AppConfig.allowDocumentsUi`（默认 `false`）。开启时系统文件应用（`com.android.documentsui`）被置为启用，关闭时恢复其默认状态。
  - “允许蓝牙”开关：保存为 `AppConfig.allowBluetooth`（默认 `false`）。与 USB 调试同一条路径，经 mdmservice 的 helper 策略写一行 component 2 的设备策略覆盖：开启写入该行令合并策略允许蓝牙，关闭删除；tekit 不主动打开蓝牙，只允许。
  - “助手”：打开 `AssistantActivity`（最近任务与应用抽屉）。
- **激活**
  - “允许自动激活”复选框：保存为 `AppConfig.autoActivation`（默认 `true`）。关闭后 `ActivationMonitor` 不再自动驱动工程模式，状态页的“激活”按钮仍可手动使用；见 [激活链路](assistant.md#app-侧自动激活策略)。
  - “停止 Daemon”（Daemon 已连接时显示，无说明行）：确认后调 `systemd.stop`。teksystemd 停掉权限守卫、回复后约 1 秒先让 tekrootd 退出（失败只记日志）再退出。自更新进行中时 teksystemd 拒绝（`BAD_REQUEST`），错误留在对话框里。本进程连过 daemon，`ActivationMonitor` 不会自动重拉；App 进程重启后若“允许自动激活”开启，会重新自动激活。
- **更新与卸载**
  - “当前版本”：versionName (versionCode)。
  - “安装更新包”（Daemon 已连接时显示）：用自写 FilePicker 选择 `tar.zst` 或其第一卷 `tar.zst.001`，App 内解包校验后以文件描述符上传给 teksystemd；更新进度显示在这一行。
  - “卸载”（红色）：打开卸载对话框，见 [卸载](#卸载)。

## 卸载

卸载对话框按当前状态给出可行的最优方案，**完整列出所有步骤**：能执行的打勾，不能执行的置灰并写明原因。方案不能编辑，用户确认后整体执行。

Daemon 已连接时，方案是 `systemd.teardown` 的六步（按顺序）：

| 步骤 | 内容 | 前提 |
| --- | --- | --- |
| `uninstall_apps` | 卸载 `managedApps` 里的应用（未安装的跳过） | — |
| `mdm_databases` | mdmservice 应用目录里删除这些包与 `app.tekit` 的行 | — |
| `mdm_policy` | 移除 tekit 写入的 USB 调试策略覆盖；从 `install_whitelist` 去掉这些包与 `app.tekit` | — |
| `system` | 恢复 Android 设置：移除无障碍服务、关闭 always-on lockdown 并清除 always-on 包（仅当它是 tekit）、取消隐藏 VPN 图标、清除 assistant（仅当它是 tekit）、恢复默认最小宽度、关闭 USB 调试、把 mdmservice 的 `ACTIVATE_VPN` app op 恢复默认、重新启用 VPN 授权对话框、文件应用恢复默认状态、删除蓝牙策略覆盖、从 `persistent_app_white_list` 去掉 tekit 与 `alwaysRunApps` | — |
| `daemon_data` | 删除 `/data/local/tmp/tekit` | rootd |
| `uninstall_self` | 卸载 `app.tekit` | — |

teksystemd 执行期间先停掉权限守卫，避免它把设置写回去；自更新进行中时拒绝。前四步立即执行，逐步收集失败（`TeardownResult.failures`，每项带 `RpcError`），一步失败不影响后面的步骤。全部成功时 teksystemd 先回复，然后等 1 秒、经 rootd 删除部署目录、让 rootd 退出、卸载 `app.tekit`、广播 MDM 刷新并退出进程；App 显示“正在完成”，随后被系统卸载。有失败时不做删除数据与卸载自身，恢复权限守卫，对话框列出失败项并可重试。

Daemon 未连接时，Daemon 的六步全部置灰，方案只有“手动卸载”：依次对 `managedApps` 里的每个包发 `ACTION_DELETE`（系统卸载确认界面），`app.tekit` 放在最后。用户在系统界面取消任何一个，队列继续下一个；`app.tekit` 被卸载后 App 进程结束，卸载未发生时对话框提示并可重试。这条路径无法恢复 MDM 应用目录、策略与 Android 设置。

## 网络页

- 主内容是 metacubexd，用 GeckoView 渲染。页面地址取当前 `VpnState.Running` 的 controller 和 secret，通过 metacubexd `#/setup` 路由的 `hostname` / `port` / `secret` 查询参数传入；VPN 未运行、启动中或失败时显示状态，不创建 GeckoView。
- 右上角：
  - “编辑配置”打开配置编辑器；
  - “重新加载内核”只在 VPN `Running` 时可用，作用于正在运行的 mihomo 内核，不重建 VPN。
- 配置编辑器根目录是 device-protected `files/mihomo`。文件树显示 `profile.yaml` 和用户自己的规则/provider 文件，隐藏 mihomo 生成的 `ui/`、`cache.db`、`.cache`、隐藏文件和临时文件。左侧树、右侧等宽字体编辑器；支持新建文件/文件夹、重命名、删除和保存，回到前台时重新读取文件树。保存使用原子写入；`profile.yaml` 保存后调用 mihomo 校验，无效时显示原因但保留文件内容。
- 内核重载由 `VpnController` 的 `ACTION_RELOAD` 触发；`TekitVpnService` 重新读取 `profile.yaml`，用原来的 `CoreOverrides`（同一个 TUN fd、controller、secret、MITM 端口）调用 `MihomoCore.start`。失败时旧内核继续运行，错误显示在网络页。
- GeckoView 只在 debug 构建带 x86_64，release 构建带 arm64-v8a；native 库不压缩存放在 APK 里，由更新包的 zstd 压缩。详细实现见 [网络页](proxy.md)。

## 配置与状态

- 唯一状态文件：device-protected `files/app-state.json`，严格 JSON，version=14：
  ```json
  {
    "version": 14,
    "config": {
      "blockTelemetry": true,
      "useLocalPolicy": true,
      "localPolicy": {
        "teaManage": true,
        "userStrategy": true,
        "devStrategy": true,
        "wobSite": true,
        "appSite": true
      },
      "usbDebugging": false,
      "allowDocumentsUi": false,
      "allowBluetooth": false,
      "alwaysRunApps": ["com.example.app"],
      "autoActivation": true,
      "findProcess": false,
      "blockVpnConsent": true,
      "logCollect": {
        "enabled": false,
        "bootTrigger": false,
        "keywords": ["FATAL EXCEPTION"],
        "presets": ["CRASH"],
        "postTriggerSeconds": 0,
        "retentionDays": 7
      }
    },
    "managedApps": ["com.example.app"],
    "appListBlocklist": ["com.example.ignored"],
    "mdmScope": ["com.example.app", "com.example.pending"],
    "displayBaseDensity": 240,
    "installClaims": [
      { "packageName": "com.example.pending", "versionCode": 12, "claimedAt": 1765152000000 }
    ]
  }
  ```
- `config.usbDebugging` 是 USB 调试开关，version 3 升级时补 `false`；开关本身由 App 持久化，设备侧由 `systemd.setPolicy` 对齐（见 [系统页](#系统页)）。
- `config.allowDocumentsUi`、`config.allowBluetooth` 是两个设备能力开关，`config.alwaysRunApps` 是始终运行的应用（受管理应用的子集），设备侧同样由 `systemd.setPolicy` 对齐；version 11 升级时补 `false` 与空数组（升级步骤见 [升级与迁移契约](upgrade.md)）。
- `config.logCollect` 是日志收集设置（`LogCollectConfig`，默认关闭、无关键词、无预置项、不延长、保留 7 天）；version 12 升级时补默认值，version 13 补 `presets: []`。teksystemd 不保存它，只在内存里使用 App 推送的副本。
- `config.autoActivation` 是“允许自动激活”，version 6 升级时补 `true`。
- `config.findProcess` 是“获取请求来源”，version 7 升级时补 `false`。
- `config.blockVpnConsent` 是“禁用 VPN 授权对话框”，version 14 升级时补 `true`；开启时 `VpnExclusiveEnsurer` 禁用 `com.android.vpndialogs/.ConfirmDialog`，关闭时恢复默认状态。
- `config.blockTelemetry`、`config.useLocalPolicy` 与 `config.localPolicy` 是“屏蔽遥测”“使用本地策略”及其 5 个子开关，默认都是 `true`；version 10 升级由旧的 `config.mocks` 换算（见 [升级与迁移契约](upgrade.md)）。其余被拦截的接口（隐藏应用、拒绝应用列表查询、本地管理的验证码接口）不是配置，由 `protocol.MockGroup` 决定。
- `appListBlocklist` 是应用列表黑名单：这些包的同步变更在确认对话框里默认不勾选、排在最后；只在“管理黑名单”里修改。version 1 升级时补空数组。
- `mdmScope` 是 tekit 在 OEM MDM 应用目录拥有（或正在安装）行的包名集合，是 `managedApps` 的超集：安装前先写入、改库后崩溃时由启动 reconcile 据它清理未交付的行，卸载后移除；稳态下等于 `managedApps`。不含 `app.tekit`（self 行单独断言、永不删除）。version 2 升级时补空数组。详见 [MDM](mdm.md#scope-与三种写入)。
- `displayBaseDensity` 是没有覆盖时的显示密度，测量前为 `null`；version 4 升级时补 `null`（见 [系统页](#系统页)）。
- `installClaims` 是已写进 `mdmScope`、结果尚未确定的安装：包名、目标 versionCode 与开始时间（毫秒）。安装结束、卸载或启动 reconcile 时移除（见 [应用列表](#应用列表)）。version 7 升级时补空数组。
- `config` 在 App 采纳 deploy 配置或修改设置前可以是 `null`。
- `ProductRuntime` 是唯一读写者；配置保存、`managedApps`、`mdmScope` 与 `installClaims` 更新通过同一个读-改-写流程（`ProductRuntime.update`），互不覆盖。写入成功后在同一把锁内发布新状态；同进程的 VPN 服务通过 `vpn` 模块的 `AppStateSource` 读这份状态，不另读文件。
- 一个进程内的所有 `AppStateStore` 实例共用一把锁。格式升级、备份与无法解码时的处理见 [升级与迁移契约](upgrade.md)：旧版本升级前原文备份到 `files/backup/app-state.json.v<N>`；无法解码的文件移到 `files/backup/app-state.json.corrupt-<ts>`，App 从空状态开始。
- 本地没有配置时，从 `systemd.deployConfig` 取 `DeployInput.appConfig` 采纳一次并持久化；之后不再被覆盖。`appConfig` 在 daemon 里是不解析的 JSON 对象，只有 App 按 `AppConfig` 严格解码；解码失败时调 `systemd.deployFail` 让本次部署失败并由 installer 报告，不采纳。bootstrap 完成后 deploy 段被清除，`deployConfig` 返回 NOT_FOUND 属正常。
- 下载地址、MITM 证书与 OEM MDM SDK 凭据编译进包，不是配置项；SDK 凭据来自 `develop/release/mdm-sdk.properties`（构建输入，不提交）。

## 激活

`EngineerModeActivation` 与 tekadbd 共用 `android/activation` 的 `EngineerModeAutomator`：

- 节点来源：App 的 AccessibilityService（`rootInActiveWindow` / `GLOBAL_ACTION_HOME`）；tekadbd 用 UiAutomation。
- 流程：打开工程模式 Activity → DEBUG&LOG → Adb Shell → 输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`（回读校验、失败重试）→ START → Home。首个命令行的按钮显示 `END` 时先点它结束仍在运行的命令，再输入并点 `START`。
- 全程用无障碍白色 overlay（`TYPE_ACCESSIBILITY_OVERLAY`）遮住工程模式 UI。拉起工程模式 Activity 前先加 overlay，并把 `startActivity` 投递到 overlay 画出首帧之后执行、Activity 带 `FLAG_ACTIVITY_NO_ANIMATION`，保证白盖先上屏、工程模式不闪现；注入点击时临时置 `FLAG_NOT_TOUCHABLE` 放行触摸，点完一拍后再挡回。连点 10 次可手动撤掉 overlay（卡死逃生）。
- 激活成功（daemon 连上）后，仍在白盖下经系统 recents 关闭工程模式任务（`systemd.recentTasks` 找到 `com.sprd.engineermode` 的 task，`systemd.taskRemove` 即 removeTask / 划卡，非 force-stop），再撤掉 overlay，用户回到原界面；关闭失败只记日志，不影响激活结果。
- 激活进度、失败步骤与错误显示在状态页“激活 Daemon”卡片的自动激活部分。

## 文件选择

所有用户选择文件的地方都用 App 自写的 `FilePickerDialog`（应用页安装应用、系统页安装更新包），不依赖系统 DocumentsUI。目标机是 Android 9，使用运行时 `READ_EXTERNAL_STORAGE` 直接浏览 `/sdcard`，默认从 Download 开始；没有更高版本的存储访问分支。

## 自更新

1. 用户用 FilePicker 选择 `tar.zst` 或分卷 `tar.zst.001`；App 用 zstd + tar 流式解包（`UpdatePackage`），只接受 `tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`，单个文件上限 512 MiB。
   - 分卷：解包读的是 `VolumeInputStream`。选中的文件读完而 tar 还没到结束记录时，说明包不完整：解包线程暂停，`SelfUpdate` 发出 `VolumeRequest`，系统页在上一卷所在目录弹出“更新包不完整，请选择第 N 卷”的 FilePicker，选好后接着读；取消则以 `BAD_REQUEST` 结束这次更新。完整的单个包读不到文件末尾，不会弹框。分卷只是把整包按字节切开，顺序选错时 zstd/tar 报格式错误。
2. 校验 version.json（严格）与 versionCode 不低于已安装版本；同版本即覆盖安装。
3. `systemd.updateBegin` → 四个文件逐个经 oneway 的 `ISystemdService.updateWrite`（参数为文件名与大小，文件以 `ParcelFileDescriptor` 传递；teksystemd 按 512KiB 一段经 tekrootd 写入 `staging/current`） → `systemd.updateCommit`。
4. 轮询 `systemd.updateStatus`：preparing / switching / restarting / installing_app / complete / failed / rolling_back / rolled_back。`updateCommit` 的回复丢失（错误码表示可能已执行）时照样轮询，由状态判断结果；轮询期间 daemon 交接给新 release，连接断开的错误与 `UNAVAILABLE`（新 daemon 还在等用户解锁、读入 `update.json`）都只算暂时不可用，继续轮询。
5. daemon 先切换并交给新 release，由新 release 安装新的 APK；App 安装失败时 daemon 把 `previous/` 互换回来。安装成功后 daemon 刷新 tekit 的 MDM 行并从新版本重新拉起 tekrootd。完整状态机见 [升级与迁移契约](upgrade.md)。
6. 上传或提交失败时 App 删除解包目录；daemon 在校验失败时清空 staging 并记 `failed`，下一次 `updateBegin` 丢弃残留会话，可直接重试。

## 错误显示

- RPC 错误使用 `ErrorCode` 与 `message`。
- 应用/配置/更新失败在对应页面的消息条或行内显示，不使用全局阻塞对话框。
