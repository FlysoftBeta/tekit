# App 实现

Primary (Managed Profile) 持有产品状态和主要界面。Companion (Main User) 承接主用户的 Assistant 入口、自动激活和 VPN 转发。角色来自进程用户及公开的用户资料列表，运行时无需 Profile Owner。界面入口见 [UX](ui.md)，存储契约见 [状态](state.md)，IPC 见 [Bridge](bridge.md)。

## 进程与角色

[`TekitApplication.onCreate`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt) 仅在进程名等于 `packageName` 时初始化运行时。它使用 device-protected Context 启动 `StaleCaches`，解析角色，设置 `VpnProcessMode.forwarder`，构造 `ProductRuntime` 并连接 Companion TUN 和 owner 通道，随后启动运行时和 `StartupCoordinator`。Primary 还会启动 `DockController` 预加载网格、图标和历史。

| `RoleResolver` 输入 | 角色 | 启动轨道 |
| --- | --- | --- |
| `currentUserId == 0` | Companion (`COMPANION`) | `ACTIVATION`、`FORWARDER_VPN` |
| 用户 ID 非零且 `profileCount == 1` | `UNSUPPORTED` | 无 |
| 用户 ID 非零且资料数为其他值，含查询失败的 `null` | Primary (`PRIMARY`) | `CORE_VPN` |

三个角色均注册 Daemon 连接监听并提供 `BridgeProvider` 的 attach 和 owner 查询入口。Primary 加载与保存产品记录，恢复自更新并在解锁后初始化日志。Companion 和 `UNSUPPORTED` 发布内存默认状态。角色在进程启动时确定，重启时重新解析。代码见 [`RuntimeRole.kt`](../../app/src/main/kotlin/app/tekit/RuntimeRole.kt) 和 [`BridgeProvider.kt`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt)。

### 管理组件声明

[Manifest](../../app/src/main/AndroidManifest.xml) 声明 `app.tekit.primary.PrimaryAdminReceiver` 为需要 `android.permission.BIND_DEVICE_ADMIN` 的 Device Admin receiver，并绑定到 `:primary_admin` 独立进程。该组件使用 [空的管理策略列表](../../app/src/main/res/xml/primary_admin.xml)。组件声明和 Android 授予 Profile Owner 身份是独立步骤，当前安装流程没有授予该身份。`TekitApplication` 在该进程命中主进程检查后直接返回，因此接收器进程不会构造产品运行时。类声明见 [PrimaryAdminReceiver.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryAdminReceiver.kt)。

## 产品运行时与业务操作

[`ProductRuntime`](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt) 管理产品记录、Daemon 会话、VPN 意图和日志。`snapshotFlow` 与监听器发布同一 `Snapshot`，字段包括 `state`、`daemonConnected`、`daemonStatus`、`permissions`、`statusText`、`lastError`，以及 `lastInstallMessage`、`lastUpdateMessage`、`lastCompanionRemoveMessage`、`lastManagedProfileDeleteMessage`、`lastAppListMessage`。

- `updateState` 和 `updateConfig` 在 Primary 持久化，在其余角色更新内存。`persistState` 用于必须先写入记录的操作。配置变更更新日志配置，Primary 将派生设备策略推送给 Daemon。写入失败发布 `lastError`。
- `daemonCall` 需要有效连接。无连接以及服务端返回 `UNKNOWN_METHOD` 或 `UNAVAILABLE` 时，通用操作入口将其报告为 `NEEDS_DAEMON`。`stopDaemon` 调用 `system.stop` 并发布断开状态。
- `startVpn` 和 `disableVpn` 供 Primary 的网络开关调用。试调密度经 `display.baseline`、`display.try`、`display.confirm`、`display.cancel`，生命周期取消成功后才清除试调记录。VPN 的一次性恢复及失败补偿见 [VPN 运行时](vpn-runtime.md)。
- 安装、卸载和自更新由对应业务入口处理。自更新覆盖 Primary 及已安装的 Companion。`removeCompanion` 与 `deleteManagedProfile` 分别发布结果。应用列表由 `appListPlan`、`appListApply` 和 `updateAppListBlocklist` 管理。`repairPermissions` 发起权限修复，`iflyLogin` 和 `startOemActivity` 委托 Daemon 打开设备入口。参见 [安装更新](installation.md) 和 [移除](removal.md)。

## Daemon 握手与 Companion 设置

1. `DaemonRegistry` 的连接变化取消正在运行的握手，并重新发布连接状态。`refresh` 可重新发起握手，`retryHandshake` 会让进行中的握手继续。Binder 死亡由注册表清除连接。
2. 握手读取 `system.hello` 和 `system.status`。协议版本不符报告 `PROTOCOL`。附着竞争导致的 `PERMISSION_DENIED` 或 `UNAVAILABLE` 按 200 ms 间隔重试，初次调用失败后最多重试三次。
3. 比较 `HelloResult.daemonVersionCode` 与 `DaemonVersionCheck.appCode`。版本不等时发布版本不匹配及可得的状态，本轮到此结束。App 和 Daemon 随同一 APK 发布，更新协议或 Bridge 时需要保持二者匹配。
4. 版本匹配后，Primary 在 `vpnPolicyLock` 下推送 `system.policy`，再读取 `system.permissions`。握手将 `UNKNOWN_METHOD` 视为可容忍的缺失能力，其余 RPC 错误进入 `lastError`。Companion 和 `UNSUPPORTED` 发布连接及 Daemon 状态。

握手的策略和权限步骤没有记录错误时，Primary 在 `companionSetupIntent == PENDING` 且本进程尚未发起设置的条件下，异步请求 `companion.setup`。空失败列表仅在记录仍为 `PENDING` 时写为 `DONE`。失败、回复不确定或进程结束使 `PENDING` 可在下次进程启动时重试，当前进程的自动触发为一次。`removeCompanion` 先持久化 `REMOVED`，写入成功才发送 RPC，该意图适用于所有移除结果。自更新保留此字段。

维护页的 `retryCompanionSetup` 接受任一记录值，要求 Primary、Daemon 已连接且没有正在执行的设置任务。它保存 `PENDING` 并重置本进程的触发标记，然后等待进行中的握手，必要时发起一轮握手。布尔返回值表示握手已发出设置请求，设置完成与否由后续 RPC 结果确定。`DONE` 和 `REMOVED` 的设置需求由用户从维护页明确发起。

握手代码见 [`HandshakeSteps.kt`](../../app/src/main/kotlin/app/tekit/HandshakeSteps.kt)、[`DaemonVersionCheck.kt`](../../app/src/main/kotlin/app/tekit/DaemonVersionCheck.kt) 和 [`DaemonRegistry.kt`](../../app/src/main/kotlin/app/tekit/DaemonRegistry.kt)。

## 解锁、VPN 与激活

[`StartupCoordinator`](../../app/src/main/kotlin/app/tekit/StartupCoordinator.kt) 每进程启动一次。Companion 在服务启动前安装 `ForwarderBackhaulRegistry.backhaul`，以 `DaemonRegistry.isConnected()` 提供回传可用性。`BootReceiver` 处理 `BOOT_COMPLETED` 并复用同一协调器。解锁后协调器启动对应 VPN 监视任务，并在 Companion 请求自动激活。各用户的开机入口独立，Daemon 的 Bridge attach 也可拉起 App 进程。

- Core 每 5 秒检查一次，配置加载期间每 200 ms 检查。配置就绪、`vpnWanted` 为真、系统同意已获得且 mihomo 配置通过验证时可启动。失败退避从 5 秒倍增至 60 秒，`Running` 或 `Starting` 重置退避。系统撤销 VPN 不改变持久化意图。
- Forwarder 每 5 秒读取主用户 `Settings.Secure.always_on_vpn_app`、服务状态和回传可用性。Daemon 可用、系统选中 tekit、已同意且服务未运行时启动。Daemon 不可用或系统已改选时停止现有服务。`VpnStartupPolicy` 将 `Running` 和 `Starting` 视为存活。Companion 依赖 Daemon 将 TUN 交给 Primary 的 Core。

Companion 的 [`ActivationController`](../../app/src/main/kotlin/app/tekit/ActivationController.kt) 接收解锁、无障碍服务连接、Daemon 死亡和启动器入口的自动激活请求。它要求服务可用、屏幕解锁、自动激活镜像值为 `1`、存在有效目标且本次开机未抑制。确认 Daemon 持续缺席 3 秒后再次检查条件。探测结果不明时不启动。自动尝试使用 device-protected SharedPreferences `activation/attemptedPeriod`，周期由开机计数和 APK 更新时间组成。状态页有独立的手动入口，手动入口不写尝试标记。激活结果由连接事件和日志反映。

## 日志采集与读取

Primary 解锁后打开共享存储 `/sdcard/tekit/logbuffer`，最多等待挂载 30 秒。容量由 `AppConfig.logCollect.bufferMegabytes` 指定，默认 64 MiB。`LogsState` 发布 `revision`、`collecting`、`lastError`，活跃采集期间的内容刷新间隔至少 250 ms。

`LogCollector` 启用后管理一条 Daemon logcat 流，先处理标记或时间边界内的积压，事件期间可读取 dmesg 和 logcat 快照。Daemon 连接时重启采集，断开时取消。连接期间流失败时，按 1 到 32 秒退避重开。`LogSession` 写入 `LogBuffer`，`LogViewBuilder` 按持久化的 `AppState.logFilter` 生成带事件锚点的视图。`LogContentProvider` (`app.tekit.logs`) 是私有 provider，向获得读授权的 `ACTION_VIEW` 提供单个事件的 `text/plain` 内容。缓冲路径和格式的升级需同步 Bootstrap 与发布产物。代码见 [日志目录](../../app/src/main/kotlin/app/tekit/logs)。
