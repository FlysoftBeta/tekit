# App 实现

Primary 在 Managed Profile 中持有产品状态并提供主要界面。Companion 在 Main User 中接入 Daemon、负责自动激活，并按本侧管理权限提供 Assistant 入口和 VPN 转发。界面入口见 [UX](ui.md)，存储契约见 [状态](state.md)，IPC 见 [Bridge](bridge.md)。

## 进程与角色

[`TekitApplication.onCreate`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt) 仅在进程名等于 `packageName` 时装配 App 运行时。[`RoleResolver`](../../app/src/main/kotlin/app/tekit/RuntimeRole.kt) 根据当前 Android 用户解析角色。用户 0 直接进入 Companion。非零用户须有同时包含当前用户和用户 0 的公开资料列表，并通过工作资料管理检查，才能进入 Primary。

| 落点与管理检查 | 角色 | 进程装配 |
| --- | --- | --- |
| Main User 的工作资料，且管理检查通过 | Primary (`PRIMARY`) | `ProductRuntime`、`PrimaryVpnStartup`、`DockController`、跨资料 VPN 会话、`CORE` 模式 |
| Main User | Companion (`COMPANION`) | `CompanionRuntime` 和自动激活。主用户管理检查通过时装配跨资料 VPN 会话、`FORWARDER` 模式及 `CompanionVpnStartup` |
| 非 Main User 且资料归属或管理检查失败 | `UNSUPPORTED` | VPN 为 `DISABLED`，启动器提供只读重装状态页 |

角色在进程启动时确定，在下一次进程启动时重新解析。Primary 使用 device-protected Context 清理缓存、加载产品记录并恢复自更新，在解锁后初始化日志。[`CompanionRuntime`](../../app/src/main/kotlin/app/tekit/companion/CompanionRuntime.kt) 使用 `DaemonRegistry` 和 `DaemonClient` 请求打开固定目标的 Primary Dock。[`BridgeProvider`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt) 提供的 Binder 附着与兼容归属查询是独立的 IPC 入口。Primary 的产品运行时和 Companion 的自动激活各自订阅 Daemon 连接。

### 管理组件声明

[Manifest](../../app/src/main/AndroidManifest.xml) 声明 `app.tekit.primary.PrimaryAdminReceiver` 为需要 `android.permission.BIND_DEVICE_ADMIN` 的 Device Admin receiver，并绑定到 `:primary_admin` 独立进程。该组件使用 [空的管理策略列表](../../app/src/main/res/xml/primary_admin.xml)。接收器进程在主进程检查处返回。Android 部署时的管理员注册见 [Bootstrap Helper](bootstrap-helper.md)。

[`ManagementUiAuthority`](../../app/src/main/kotlin/app/tekit/ManagementUiAccess.kt) 的工作资料检查要求 tekit 是 Managed Profile 的 Profile Owner、指定接收器处于激活状态，且该接收器可读取本侧 Always-on VPN 策略。`mainUserVpnAllowed` 要求 tekit 是本侧的 Device Owner 或 Profile Owner，并满足相同的接收器与策略读取条件。Android 10 及更新版本也检查 Lockdown 策略是否可读。VPN 尚未配置时也可通过检查。进程启动时使用工作资料检查决定 Primary 角色，使用主用户检查决定 Companion 的 VPN 装配。产品入口在窗口使用期间检查本侧权限。跨资料授权在获取持久 URI 读权限和提交资料记录前分别检查本侧权限。授权操作未提交时，释放该次操作新取得的持久 URI 读权限。

## 产品运行时与业务操作

[`ProductRuntime`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt) 管理产品记录、Daemon 会话、VPN 意图和日志。`snapshotFlow` 与监听器发布同一 `Snapshot`，字段包括 `state`、`daemonConnected`、`daemonStatus`、`permissions`、`statusText`、`lastError`，以及 `lastInstallMessage`、`lastUpdateMessage`、`lastCompanionRemoveMessage`、`lastManagedProfileDeleteMessage`、`lastAppListMessage`。

- `updateState` 和 `updateConfig` 由 Primary 持久化。`persistState` 用于必须先写入记录的操作。配置变更更新日志配置，Primary 将派生设备策略推送给 Daemon。写入失败发布 `lastError`。
- `daemonCall` 需要有效连接。无连接以及服务端返回 `UNKNOWN_METHOD` 或 `UNAVAILABLE` 时，通用操作入口将其报告为 `NEEDS_DAEMON`。`stopDaemon` 调用 `system.stop` 并发布断开状态。
- `startVpn` 和 `disableVpn` 是 Primary 的本地操作。它们等待记录加载，在 `profileVpnLock` 下保存 `vpnWanted` 并向跨资料会话发布，再唤醒 `PrimaryVpnStartup`。试调密度经 `display.baseline`、`display.try`、`display.confirm`、`display.cancel`，生命周期取消成功后才清除试调记录。
- 域内安装、启动和卸载使用当前资料的 Android 接口。域外目录登记和删除、Main User 包的安装和卸载各有独立入口与结果。自更新覆盖 Primary 及已安装的 Companion。`removeCompanion` 与 `deleteManagedProfile` 分别发布结果。系统应用清单由 `appListPlan`、`appListApply` 和 `updateAppListBlocklist` 管理。`repairPermissions` 发起权限修复，`iflyLogin` 和 `startOemActivity` 委托 Daemon 打开设备入口。参见 [安装更新](installation.md) 和 [移除](removal.md)。

## Daemon 握手与 Companion 设置

1. `DaemonRegistry` 的连接变化取消正在运行的握手，并重新发布连接状态。`refresh` 可重新发起握手，`retryHandshake` 会让进行中的握手继续。Binder 死亡由注册表清除连接。
2. 握手读取 `system.hello` 和 `system.status`。协议版本不符报告 `PROTOCOL`。附着竞争导致的 `PERMISSION_DENIED` 或 `UNAVAILABLE` 按 200 ms 间隔重试，初次调用失败后最多重试三次。
3. 比较 `HelloResult.daemonVersionCode` 与 `DaemonVersionCheck.appCode`。版本不等时发布版本不匹配及可得的状态，本轮到此结束。App 和 Daemon 随同一 APK 发布，更新协议或 Bridge 时需要保持二者匹配。
4. 版本匹配后，Primary 在 `vpnPolicyLock` 下推送 `system.policy`，再读取 `system.permissions`。握手将 `UNKNOWN_METHOD` 视为可容忍的缺失能力，其余 RPC 错误进入 `lastError`。

握手的策略和权限步骤没有记录错误时，Primary 在 `companionSetupIntent == PENDING` 且本进程尚未发起设置的条件下，异步请求 `companion.setup`。空失败列表仅在记录仍为 `PENDING` 时写为 `DONE`。失败、回复不确定或进程结束使 `PENDING` 可在下次进程启动时重试，当前进程的自动触发为一次。`removeCompanion` 先持久化 `REMOVED`，写入成功才发送 RPC，该意图适用于所有移除结果。自更新保留此字段。

维护页的 `retryCompanionSetup` 接受任一记录值，要求 Primary、Daemon 已连接且没有正在执行的设置任务。它保存 `PENDING` 并重置本进程的触发标记，然后等待进行中的握手，必要时发起一轮握手。布尔返回值表示握手已发出设置请求，设置完成与否由后续 RPC 结果确定。`DONE` 和 `REMOVED` 的设置需求由用户从维护页明确发起。

握手代码见 [`HandshakeSteps.kt`](../../app/src/main/kotlin/app/tekit/HandshakeSteps.kt)、[`DaemonVersionCheck.kt`](../../app/src/main/kotlin/app/tekit/DaemonVersionCheck.kt) 和 [`DaemonRegistry.kt`](../../app/src/main/kotlin/app/tekit/DaemonRegistry.kt)。

## 解锁、VPN 与激活

[`BootReceiver`](../../app/src/main/kotlin/app/tekit/BootReceiver.kt) 接收 `BOOT_COMPLETED`，由 App 进程入口装配对应角色的启动逻辑。[`PrimaryVpnStartup`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpnStartup.kt) 和 [`CompanionVpnStartup`](../../app/src/main/kotlin/app/tekit/companion/CompanionVpnStartup.kt) 均在解锁后监视本侧 VPN。两侧的 VPN 策略、启动和关闭可独立于 Daemon 会话运行。

- Core 等待配置加载，保存的 `vpnWanted` 为真时协调本侧 VPN 策略，并在策略就绪、mihomo 配置通过验证且服务未运行时启动。配置加载期间每 200 ms 检查，加载后每 5 秒或由意图变更唤醒。
- Forwarder 每 5 秒或由会话状态及意图变更唤醒。跨资料会话确认开启意图后协调 Main User 的 VPN 策略。服务使用跨资料会话向 Core 提供 TUN。断线时停止服务，收到已确认的关闭意图时还撤销本侧 tekit 的策略。两侧启动失败退避从 5 秒倍增至 60 秒，`Running` 和 `Starting` 均视为存活。

[`ProfileVpnPolicy`](../../app/src/main/kotlin/app/tekit/ProfileVpnPolicy.kt) 在各自的 Android 用户中通过管理权限配置 Always-on VPN 和 Lockdown，由 Android 授予 VPN 权限。策略检查分别报告其他 VPN 包占用、管理员权限不足、需要配置或授权等状态。关闭时仅尝试撤销本侧的 tekit 策略。跨资料配对、两侧授权条件和服务收尾见 [VPN 运行时](vpn-runtime.md)。

Companion 的 [`ActivationController`](../../app/src/main/kotlin/app/tekit/ActivationController.kt) 接收解锁、无障碍服务连接、Daemon 死亡和启动器入口的自动激活请求。它要求服务可用、屏幕解锁、自动激活镜像值为 `1`、存在有效目标且本次开机未抑制。确认 Daemon 持续缺席 3 秒后再次检查条件。探测结果不明时不启动。自动尝试使用 device-protected SharedPreferences `activation/attemptedPeriod`，周期由开机计数和 APK 更新时间组成。状态页有独立的手动入口，手动入口不写尝试标记。激活结果由连接事件和日志反映。

## 日志采集与读取

Primary 解锁后打开共享存储 `/sdcard/tekit/logbuffer`，最多等待挂载 30 秒。容量由 `AppConfig.logCollect.bufferMegabytes` 指定，默认 64 MiB。`LogsState` 发布 `revision`、`collecting`、`lastError`，活跃采集期间的内容刷新间隔至少 250 ms。

`LogCollector` 启用后管理一条 Daemon logcat 流，先处理标记或时间边界内的积压，事件期间可读取 dmesg 和 logcat 快照。Daemon 连接时重启采集，断开时取消。连接期间流失败时，按 1 到 32 秒退避重开。`LogSession` 写入 `LogBuffer`，`LogViewBuilder` 按持久化的 `AppState.logFilter` 生成带事件锚点的视图。`LogContentProvider` (`app.tekit.logs`) 是私有 provider，向获得读授权的 `ACTION_VIEW` 提供单个事件的 `text/plain` 内容。缓冲路径和格式的升级需同步 Bootstrap 与发布产物。代码见 [日志目录](../../app/src/main/kotlin/app/tekit/logs)。
