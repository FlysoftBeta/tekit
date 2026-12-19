# Daemon 实现

`tekit-daemon` 以 UID 1000 运行，每个实例服务一个 Managed Profile。Primary (Managed Profile) 持有产品意图和状态，Companion (Main User) 位于用户 0。Daemon 通过 `MainScope` 管理用户 0 的设置和包操作。RPC 方法见 [protocol.md](protocol.md)，连接和描述符归属见 [bridge.md](bridge.md)。设备平台约束见 [架构](../architecture/README.md)。

## 进程入口与启动

`DaemonMain.main` 仅接受 `boot <userId>` 或 `daemon <userId>`。参数不匹配或用户 ID 超出 `1..99999` 时退出码为 1。参数有效时调用 `Os.setsid()`，按需准备主 Looper，并设进程名为 `tekit-daemon`。

1. `DaemonRuntime` 先声明单实例，决定独占实例、交接或请求已运行的实例重连。
2. Daemon 尝试脱离启动者 cgroup，建立系统 Context，通过 `ProfileDevices.profiles(0)` 校验目标存在且为 managed profile。
3. Daemon 建立用户作用域、服务封装、协程作用域、生命周期和 Binder 服务，注册 RPC 方法和退出钩子。
4. Daemon 持锁并开始服务锁套接字，进入 `SERVING`，按交接结果重建 Primary 进程，然后运行 Primary 连接循环。
5. Daemon 建立并发布 Primary 会话，初始化包服务，完成 `firstSession`，再启动 Companion 连接循环。

若已运行的实例继续工作，新进程退出码为 0。实例锁绑定或交接失败时退出码为 1。Daemon 的 Provider 连接可唤起停止的对应 App 进程。启动辅助进程的所有权见 [bootstrap-helper.md](bootstrap-helper.md)。

## 实例锁与交接

实例锁使用抽象套接字 `app.tekit.daemon`。绑定失败时探测持有者，将存活持有者区分为 `InUse`。每条连接处理一个请求。Daemon 根据 `LocalSocket.peerCredentials` 识别调用方，授权范围为 UID 1000 和已连接的 Primary UID。让渡仅接受 UID 1000，停止由持有者自己的生命周期执行。

| 请求 | 字节 | 行为 |
| --- | --- | --- |
| `ATTACH_REQUEST` | `0x41` | 请求重新连接 Primary |
| `YIELD_REQUEST` | `0x59` | 请求让渡 |
| `VERSION_REQUEST` | `0x56` | 返回大端整数 `DaemonVersion.code` |
| `TARGET_REQUEST` | `0x55` | 返回大端整数 `targetUserId` |
| EOF | `-1` | 不执行操作 |

`daemon` 模式对已有持有者执行 `TAKE_OVER`。`boot` 模式在目标一致且持有者版本大于等于启动版本时发送 attach 并退出。目标不同、目标或版本无法读取、持有者版本较低时执行 `TAKE_OVER`。

交接时，新 Daemon 先尝试向同版本 Primary 预告其 Binder，再通过实例锁请求持有者让渡，轮询绑定最多 35 秒。让渡请求适用于各构建版本。预告结果是 `ANSWERED`、`PERSISTENT` 或 `NO_ANSWER`，其中 `PERSISTENT` 在取得锁后触发 Primary 进程重建。

`Handoff` 同时只启动一个替换进程，并发请求共享结果。替换进程继承输出，使用已安装 APK 的 `sourceDir` 作为 `CLASSPATH`。参数由 `daemonProcessArguments(targetUserId)` 生成，对应 `/system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain daemon <userId>`。持有者收到替换进程的让渡请求才确认交接。等待期间持有者继续服务，替换进程退出或无应答时也继续服务。

- `restartFrom(sourceDir, targetUserId)` 最多等待 120 秒。空路径、正在停止、启动失败或等待超时会记录 `lastError` 并返回 false。
- `system.restart` 要求 Primary 会话和非空 `sourceDir`，在独占作用域内重启。成功安排回复后退出，失败返回 `INTERNAL`。
- `scheduleRestartFrom(sourceDir)` 延迟 500 毫秒开始重启，成功后安排退出，失败时当前实例继续服务。
- `system.stop` 经 `MainScope` 将当前启动计数写到 `Settings.Global.tekit_auto_activation_suppressed_boot`。写入失败只记录日志。停止单独进入 `STOPPING`，等待 500 毫秒后关闭实例。

## 生命周期与会话资源

| 状态 | 进入条件与行为 |
| --- | --- |
| `STARTING` | 创建生命周期，独占调用返回 `UNAVAILABLE` |
| `SERVING` | `startServing()` 后可接受独占调用，重复进入为无操作 |
| `EXCLUSIVE` | 独占操作持有实例，后续独占请求最多等待 5 秒。释放时只结束同名操作的独占 |
| `STOPPING` | 停止释放等待者，后续独占请求返回 `UNAVAILABLE` |

`Lifecycle.stop()` 只运行一次退出钩子并以退出码 0 结束。每个钩子在线程中运行，最长等待 10 秒，超时则中断并记录。资源清理包括两条连接、Ensure 循环和显示密度所有者。交接成功时 `scheduleExitAfterReply()` 进入 `STOPPING`，延迟 500 毫秒执行退出。

Primary 会话创建目标用户的 `Packages` 和 `Installer`，也给 `MainScope` 提供用户 0 的包管理 Binder。Primary 断开时清除相应会话与包服务引用。Companion 连接单独发布 `companionSession`，断开时清除这一引用。`BootCoordinator` 在 Companion 连接时测量一次用户 0 的显示基线，失败只更新 `lastError` 和日志。

`DaemonRuntime` 组合通用处理器与文件处理器，完整方法归属见 [protocol.md](protocol.md)。类型化调用由 `DaemonServer` 实现。意外处理器异常由 `Handlers` 封装，并记录 `lastError`。

## 用户 0 作用域与策略

| 资源 | 所有权与生命周期 |
| --- | --- |
| `settings` | 随实例创建的用户 0 `SettingsStore` |
| `display` | 随实例创建，优先使用 Companion 会话的 window manager，缺失时使用 Primary 会话 |
| `packages`、`installer` | Primary attach 时创建的用户 0 包服务，随 Primary detach 清除 |
| `ensureEngine` | Primary 首次 attach 时创建，独占策略方法、安装配置或退出流程调度 |
| `appUid` | 优先取 Companion 会话 UID，缺失时解析用户 0 的 `app.tekit` UID |
| `mainCompanionInstalled` | 每次查询用户 0 的包服务，包缺失或状态不可读为 false |
| `baseline` | 每个实例记录一次，由 Companion attach 或显式测量填充 |

`EnsureEngine` 在内存保留最近一次 `DevicePolicy`。没有策略时不应用设置。循环启动后立即执行并每 10 秒重复，apply、repair 和 snapshot 与每轮 Ensure 共用 `passLock`。stop 等待正在执行的一轮完成并保留策略。每轮处理单项失败时记录并继续。

`system.policy` 更新策略，有 Companion 时应用并启动循环，缺失时只记录策略。`system.permissions` 返回当前快照。`system.repair` 在 Companion 存在时应用策略并返回快照，缺失时只返回快照。引擎尚未创建时以上方法返回 `UNAVAILABLE`。

快照包含 `accessibility`、`vpnAppOp`、`alwaysOnVpn` 和 `lockdown`，分别表示 tekit 无障碍服务是否启用、用户 0 App 的 VPN AppOp 是否获准、用户 0 的常驻 VPN 是否为 tekit，以及 lockdown 是否启用。VPN 字段用于报告读取结果。当前 App 的跨资料 VPN 数据路径由两侧 App 会话管理。策略还将 `autoActivation` 以 `1` 或 `0` 写到用户 0 的 `AUTO_ACTIVATION_ENABLED_KEY`，由 Companion 读取。`system.stop` 是启动抑制键的唯一写入者。

## Companion 安装配置

`companion.setup` 是由 Primary 发起的无参独占调用，Daemon 持有操作顺序和清理边界。处理器要求有效的目标 Profile、已连接的 Primary、用户 0 包服务、安装器与 Ensure。运行期间持有开始时取得的服务引用。缺少会话、服务或已记录策略时返回或记录 `UNAVAILABLE`。

1. 暂停 Ensure，确认策略已记录，并尝试恢复 `Settings.Global.tekit_companion_setup_journal` 中的操作。恢复或清除日志失败时保留日志并结束本次配置。
2. 捕获 Private DNS 和 `mdmservice` UID，写入并在 2 秒内读回日志。`mdmservice` 是 Main User 的 Always-on 提供者，或 UID 与日志不一致时，操作返回 `UNAVAILABLE`。
3. 在临时 Private DNS 窗口中完成目录登记和安装。需要安装时使用 Primary APK，安装等待最长 120 秒。已安装时核验安装登记。
4. 应用记录中的策略，读回包版本、无障碍、Assistant 和自动启动镜像，验证窗口为 5 秒，间隔 200 毫秒。最后核验 self row 的版本和摘要。

任一阶段失败即停止后续阶段，记录 `CompanionSetupFailure(error: RpcError)`。收尾恢复本次尝试修改的 Private DNS 和 `mdmservice` 运行状态，恢复成功后清理日志，并在 Companion 已安装时恢复 Ensure。已写入的 self row 和已完成的安装保留。空失败列表表示安装配置成功。VPN 策略与授权由各侧 App 通过 Android 管理，见 [VPN 运行时](vpn-runtime.md)。

写入日志的格式头为 `tekit.companion.setup.journal/2`，字段为 `private_dns_mode`、`private_dns_specifier` 和 `mdmservice_uid`。每项写为一行 `key=value`，字符串用百分号编码，`~` 表示 null，整数用规范十进制。读入时严格校验格式与字段。兼容 `/1` 的 VPN 字段用于恢复保护检查：记录中的非空 Always-on 包必须与当前包一致，记录为 Lockdown 时当前也须具有非空 VPN 包及 Lockdown。检查失败时需通过 Android 恢复保护后重试。可恢复项为 Private DNS 与 `mdmservice` 状态，VPN 快照字段仅供检查。

卸载和删除的接口见 [removal.md](removal.md)，更新路径和确认边界见 [installation.md](installation.md)。

## 窗口、任务与设备动作

- `display.baseline` 返回用户 0 的显示基线。缺少基线时，仅在 `measure=true` 时测量，否则返回 `NOT_FOUND`。`display.try` 要求 Primary 会话和正数密度，应用试值并启动 10 秒恢复计时，重复试用保留首次恢复值。`display.confirm` 清除计时器并保留试值。`display.cancel` 和关闭时恢复开放试用。WindowManager 缺失、断开、拒绝分别对应 `UNAVAILABLE`、`DISCONNECTED`、`PERMISSION_DENIED`。
- `dock.open` 仅供 Companion 调用，在目标 Profile 打开固定 Dock 组件。处理器要求 Companion 会话存在且目标仍是用户 0 的 Managed Profile。`system.startActivity` 由 Primary 独占调用，接受扁平的 `package/activity`。两者的启动等待为 30 秒，超时为 `TIMEOUT`，进程非零退出为 `INTERNAL`。
- `system.reboot` 调用 `PowerManager.reboot(null)`，安全拒绝为 `PERMISSION_DENIED`，不支持为 `INTERNAL`。设备重启可能使回复中断。
- `SystemTasks` 查询目标用户的最近任务，最多读取 32 条，Android 10 起通过 `IActivityTaskManager`，Android 9 通过 `IActivityManager`。任务列表在包服务可用时按安装状态过滤，并将活动时间换算为墙上时间。任务快照通过 JPEG 管道返回。
- `ForegroundUsage` 读取从 `since` 到当前的目标用户 resume 事件，按 `package/class` 跳过 `ignoredActivities`，合并同包的连续恢复，保留至多 2000 条最新记录。读取依赖会话中的 `usageStatsManager`。

## 安装与系统服务

`FrameworkInstall` 校验安装请求、管理安装白名单并在指定用户下运行一个 base 和 splits 的 `PackageInstaller` 会话。安装器负责各文件的大小、摘要、提交结果及安装后版本确认。卸载等待上限为 60 秒，包已不存在视为成功，需要用户确认时返回 `PERMISSION_DENIED`。

`SelfRegistration` 负责目录中的 self row。`companion.setup`、有 Companion 的 `update.install`、有 Companion 的 `mdm.appListApply` 及满足恢复条件的 `companion.remove` 各自承担对应的目录写入。安装和目录刷新由调用操作编排，Companion 连接仅触发显示基线。见 [mdm.md](mdm.md)。

`ProviderClient` 用系统身份打开外部 Provider，对不可用状态重试 2 秒，并将失败映射为 `RpcException`。`SettingsStore` 经 settings Provider 访问 Secure 和 Global 设置，用户级操作传入 `_user`，并串行执行列表读改写。`IflyLogin` 读取 OEM 登录 Provider，响应上限为 1 MiB，缺少用户、学校或班级时返回登出，结构畸形为 `PROTOCOL`。

## 升级与代码入口

- 锁名称、请求字节和启动参数由 App、安装辅助进程与运行中的 Daemon 共享。调整时需要协调发布并验证实例交接。
- 目标用户经范围和 Managed Profile 双重校验。用户 0 的操作通过 `MainScope` 归属。
- 新通用方法注册到 `Handlers` 或 `FileHandlers`，需要独占的方法登记到 `MutatingMethods`。长生命周期的资源注册退出钩子。
- Ensure 写入依赖已记录策略与 Companion 包的实时安装状态。保留安装配置日志的读写兼容，让下一次配置能够完成恢复。
- 更新重启使用已安装的 Primary APK 和对应的目标用户。`firstSession` 完成与 Companion 连接的启动顺序属于调度契约。

| 路径 | 职责 |
| --- | --- |
| [DaemonMain.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt)、[DaemonTarget.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonTarget.kt)、[DaemonRuntime.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt) | 入口、目标校验、资源组合 |
| [DaemonLock.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonLock.kt)、[Handoff.kt](../../daemon/src/main/kotlin/app/tekit/daemon/Handoff.kt)、[Lifecycle.kt](../../daemon/src/main/kotlin/app/tekit/daemon/Lifecycle.kt) | 实例锁、交接、生命周期 |
| [MainScope.kt](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt)、[EnsureEngine.kt](../../daemon/src/main/kotlin/app/tekit/daemon/ensure/EnsureEngine.kt) | 用户 0 资源及策略 |
| [CompanionSetupHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupHandlers.kt)、[CompanionSetupFlow.kt](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupFlow.kt)、[CompanionSetupRecovery.kt](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupRecovery.kt) | 安装配置、验证、恢复 |
| [FrameworkInstall.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/FrameworkInstall.kt)、[UpdateFlow.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt) | 包安装、跨位置更新 |
| [DockHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/companion/DockHandlers.kt)、[DisplayRouting.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DisplayRouting.kt)、[SystemHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/SystemHandlers.kt)、[CoreHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/CoreHandlers.kt) | Dock、显示及系统动作 |
| [BootCoordinator.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/BootCoordinator.kt)、[SelfRegistration.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/SelfRegistration.kt) | 连接时的显示基线、目录 self row |
