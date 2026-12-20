# VPN 运行时

Primary (Managed Profile) 和 Companion (Main User) 的 VPN 服务各自建立一个 TUN。Companion 保留原始文件描述符，Primary 通过跨资料 Binder 会话调用 `ICompanionVpnEndpoint.take()` 取得 Main User TUN 的文件描述符副本。Primary 中的同一个 mihomo 实例直接读写两个 TUN。文件描述符交接和流量处理均独立于 Daemon。

两种模式共用 `TekitVpnService` 和 `VpnController`。Primary 同时运行 [Rewriter](rewriter-runtime.md)。文件描述符和连接归属的桥接契约见 [跨资料 VPN 会话](bridge.md#跨资料-vpn-会话)，平台验证边界见下文。

## 服务入口和状态

`TekitApplication` 在装配运行时为 Primary 选择 `VpnProcessMode.CORE`，为通过主用户管理检查的 Companion 选择 `FORWARDER`。服务与跨资料 VPN 会话读取同一个进程模式。会话安装检查本机 Android 用户和应用身份，Core 可在会话缺失时独立运行。默认模式 `DISABLED` 对应未装配 VPN 的进程，`TekitVpnService` 在该模式下结束本次启动。角色条件见 [App 实现](app.md#进程与角色)。

`VpnController` 通过 `VpnService.prepare(context)` 获取授权 Intent，向服务发送 `ACTION_START`、`ACTION_STOP` 和 `ACTION_RELOAD`，并发布 `VpnState`。

| 状态 | 含义 |
| --- | --- |
| `Stopped` | 服务未运行或已正常结束 |
| `Starting` | 服务正在初始化 |
| `Running(controller, secret, rewriterPort)` | Core 发布 `127.0.0.1:9097`、随机控制器密钥及 Rewriter 端口。Forwarder 发布 `("forwarder", "", 0)` |
| `Failed(message)` | 服务启动失败，并携带失败说明 |

用户尚未解锁时，`onStartCommand` 停止本次服务启动并返回 `START_NOT_STICKY`。解锁后，空 Intent、`ACTION_START` 和 `SERVICE_INTERFACE` 进入前台并调度启动，返回 `START_STICKY`。`ACTION_STOP` 调度清理后停止服务，`ACTION_RELOAD` 调度重载，两者及其他 action 均返回 `START_NOT_STICKY`。服务操作在单线程 `tekit-vpn` 上执行。通知渠道为 `vpn`，通知 ID 为 `9097`，Android 14 及以上使用 `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`。

## Primary 的 TUN 和内核

Core 启动要求 App 已发布 `VpnConfig`，且 APK 包含 `BuildConfig.DEFAULT_REWRITER_PEM`。服务准备设备保护存储下的 `files/mihomo` 和 `ui` 子目录，安装 metacubexd 静态文件，然后启动本地 Rewriter。它读取 `files/mihomo/profile.yaml`，文件缺失时使用内置 `MATCH,DIRECT` 配置。控制器密钥由 16 个随机字节编码为十六进制字符串。

两种模式使用同一个 TUN 构造器。会话名为 `tekit`，MTU 为 9000，地址为 `172.19.0.1/30` 与 `fdfe:dcba:9876::1/126`，路由为 `0.0.0.0/0` 与 `::/0`，DNS 为 `172.19.0.2`。TUN 使用非阻塞模式，Android 10 及以上将其标为非计量。构造器排除 `app.tekit` 的套接字以避免控制器、内核和 Rewriter 流量回流。`establish()` 返回空值时，服务以 VPN 授权已撤销结束本次启动。

Core 先启动自身 TUN 并报告就绪，随后轮询 Companion 租约。服务通过 `detachFd()` 取出文件描述符，将下列 `CoreOverrides` 交给 `MihomoCore.start`。

| 字段 | 用途 |
| --- | --- |
| `tunFd`、`forwardTunFd?` | Primary TUN 和可选的 Companion TUN |
| `rewriterPort`、`rewriterRules` | 本地 Rewriter 端口及渲染后的 mihomo 域名规则 |
| `controller`、`secret`、`uiDir` | 控制器地址、控制器密钥和 Dashboard 路径 |
| `findProcess` | 连接归属查询开关 |

描述符在进入原生启动调用后由原生端负责。原生端关闭配置失败时未被 mihomo 监听器接管的新描述符，既有监听器持有的描述符按监听器生命周期处理。若原生调用尚未执行，Kotlin 服务负责关闭已转出的描述符。原生启动成功后，服务发布 `Running` 并启动轮询。

## Companion 转发和第二路入站

The [VPN channel of the cross-profile bridge](bridge.md#跨资料-vpn-会话) supplies the current switch value and core readiness. Companion checks both, its local management authority, the session and the retry deadline before and after creating the Main User TUN. Primary acknowledges the mounted token. After 10 seconds without acknowledgment, Companion withdraws the lease, stops the service and waits 15 seconds before retrying.

If the work profile pointer is missing or selects another profile, Companion loses the session and clears the published TUN lease. An unknown switch value stops forwarding while leaving Always-on VPN and Lockdown in place. Lockdown can block Main User network access until the session recovers. A confirmed off value tells Companion to withdraw the policy.

Primary 运行后每 2 秒检查 Companion 通道。尚未挂载且通道不可用时逐步退避至最多 60 秒。同步的 `take` 在 IO dispatcher 执行，采样等待上限为 2 秒。服务在 VPN worker 应用结果，关闭超时后返回或取消时未交付的副本。

| 通道结果 | 内核当前 token | 处理 |
| --- | --- | --- |
| `Unavailable` 或 `Absent` | 无 | 保持单路入站 |
| `Unavailable` 或 `Absent` | 有 | 移除第二路入站 |
| `Offered(token)` | 无 | 挂载第二路入站 |
| `Offered(token)` | 相同 | 关闭重复副本 |
| `Offered(token)` | 不同 | 替换第二路入站 |

第二路入站名为 `companion-tun`。挂载、替换和移除时，服务以正在运行的 Core 保存的 profile 和目标 `forwardTunFd` 调用 `MihomoCore.start`，沿用 Primary TUN、Rewriter 端口和控制器。原生端确认第二路监听器已启动后，服务才报告挂载 token。应用失败进入服务失败与清理流程。

## 策略、连接归属与重载

`PrimaryVpn` publishes the active `VpnConfig` to the service through `VpnStateSource` when the saved VPN switch is on. It publishes `null` when the switch is off. `findProcess`, `blockTelemetry`, `useLocalPolicy` and `localPolicy` come from `AppConfig`. Packages come from `AppState.managedApps` and the in-process `PendingInstalls` set. `VpnConfig.toPolicy()` combines the three package inputs, drops blanks and removes duplicates. Rewriter reads the policy for each request. The device installation rules also include `app.tekit`. The VPN service reads the current local administrator window from `LocalAdminController` for each request.

`findProcess` 在启动和手动重载时应用。启用时，`ConnectionOwners` 注册为 `MihomoCore.ownerResolver`。Android 10 起查询 `ConnectivityManager.getConnectionOwnerUid`，较低版本通过 `ProcNetSockets` 查询。查询结果按 app id 映射为包名，多包共享 UID 时使用 `sharedUserId`。包变更广播使映射失效，关闭解析器时注销广播接收器。

`companion-tun` 的连接归属由 Primary 的 `CompanionOwnerBridge` 经跨资料 AIDL 交给 Companion 查询。会话缺失、调用失败或未知归属返回空结果。其他入站在 Core 所在用户查询。消息与鉴权见 [Bridge](bridge.md)。

`VpnController.reload` 受理运行中的 Core，且同一时间只接受一次手动重载。`KernelReloadState` 依次反映 `Idle`、`Running` 和 `Succeeded` 或 `Failed(message)`。服务重读 profile 和 `findProcess`，用当前描述符和其余覆盖项调用 `MihomoCore.start`。profile 编辑在下次手动重载或服务启动时读取。重载错误由 `KernelReloadState` 报告。原生端解析失败时保留既有监听器，配置应用后若主 TUN 未启动，原生端清理内核。

## 每用户策略与关闭流程

Primary 持久化 `AppState.vpnWanted`，在进程内通知 `PrimaryVpnStartup`，并通过跨资料会话向 Main User 发布该意图。`CompanionVpnStartup` 监视会话和收到的意图。两侧通过 `ProfileVpnPolicy` 在各自 Android 用户内检查 Always-on 选择、Lockdown 和 `VpnService.prepare` 授权，通过 DPM 配置 tekit 为 Always-on VPN 并开启 Lockdown，由 Android 授予 VPN 权限。平台 API 与兼容条件见 [状态 Primitive](../primitives/05-state.md#57-devicepolicymanager-vpn-策略)。

The Managed Profile core can run without a Companion session. “连接 Companion” on Primary's Network page starts the session after establishing or reusing the status sharing grant. The VPN session uses its own URI grant, and the saved VPN switch keeps its current value. Main User follows the switch when the VPN channel reports an authenticated on value and local policy is ready. Android management authority in Main User is a separate prerequisite. The local status reflects an existing Always-on provider, insufficient administrator authority or a failed policy read. System-initiated service starts also check that the user is unlocked. The forwarder checks that the session and core are ready to receive its TUN. [Cross-profile handoff](bridge.md#cross-profile-handoff)

关闭时 Primary 先保存关闭意图。两侧在各自用户内尝试撤销 tekit 的 DPM 策略并收尾本地服务。Main User 只对会话确认的关闭意图执行策略撤销，断开或意图未知时仅停止转发。DPM 拒绝或配置仍存在时，策略与运行状态可以不同，Lockdown 也可能继续限制网络。Companion 设置和移除是独立的维护操作，见 [Daemon](daemon.md) 和 [移除](removal.md)。

Android 撤销 VPN 授权或服务销毁时也进入服务清理。Core 关闭本地管理员窗口、取消轮询、清除 token，停止 mihomo、关闭 Rewriter 和归属解析器。Forwarder 先取消并等待 offer 任务，再从本进程的会话撤回发布的描述符，最后释放本地 TUN。撤回失败也会释放本地 TUN。两种模式均发布结束状态并移除前台通知，`onDestroy` 会保留当前的 `Failed` 状态并取消服务的协程作用域。

## 升级注意事项

- 新增描述符路径时，须明确 `detachFd()` 前后、原生入口失败及监听器关闭时的所有权。每个新 Companion TUN 使用新 token。token 与描述符归属由[跨资料 VPN 会话](bridge.md#跨资料-vpn-会话)约定。
- `CrossProfileVpnSession` 在服务启动前装配进程模式和本侧会话。Companion 每次检查转发条件时核对主用户管理权限和会话可用性，系统 Always-on 入口也使用该检查。
- Rewriter 所用 PEM 随 APK 编译，打包与设备、主机的证书约定见 [发布](release.md)。运行中重载沿用当前 `CoreOverrides.rewriterRules`，新域名集合在下次 Core 启动时生成。
- 目标系统需要验证 DPM 策略配置及撤销、跨资料 URI 授权与撤回、重启和工作资料暂停后的恢复，以及跨资料 TUN 的实际读写、连接归属和 Lockdown 的断线行为。代码中的会话与挂载状态仅表示对应的检查有结果。

## 代码路径

| 路径 | 职责 |
| --- | --- |
| [TekitVpnService.kt](../../vpn/src/main/kotlin/app/tekit/vpn/TekitVpnService.kt)、[VpnController.kt](../../vpn/src/main/kotlin/app/tekit/vpn/VpnController.kt)、[VpnState.kt](../../vpn/src/main/kotlin/app/tekit/vpn/VpnState.kt) | 服务、状态和应用动作 |
| [TekitApplication.kt](../../app/src/main/kotlin/app/tekit/TekitApplication.kt)、[VpnProcessMode.kt](../../vpn/src/main/kotlin/app/tekit/vpn/VpnProcessMode.kt) | 按角色选择 VPN 模式 |
| [PrimaryVpnStartup.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpnStartup.kt)、[CompanionVpnStartup.kt](../../app/src/main/kotlin/app/tekit/companion/CompanionVpnStartup.kt) | 两侧 VPN 策略收敛和服务启动 |
| [CompanionTunChannel.kt](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionTunChannel.kt)、[CompanionTunPolicy.kt](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionTunPolicy.kt)、[CrossProfileVpnSession.kt](../../vpn/src/main/kotlin/app/tekit/vpn/CrossProfileVpnSession.kt) | 租约接口、采样决策和跨资料会话 |
| [ConnectionOwners.kt](../../vpn/src/main/kotlin/app/tekit/vpn/ConnectionOwners.kt)、[ProcNetSockets.kt](../../vpn/src/main/kotlin/app/tekit/vpn/ProcNetSockets.kt)、[CompanionOwnerBridge.kt](../../vpn/src/main/kotlin/app/tekit/vpn/CompanionOwnerBridge.kt) | 连接归属识别 |
| [VpnConfigMapping.kt](../../app/src/main/kotlin/app/tekit/primary/VpnConfigMapping.kt)、[VpnStateSource.kt](../../vpn/src/main/kotlin/app/tekit/vpn/VpnStateSource.kt)、[LocalAdminController.kt](../../vpn/src/main/kotlin/app/tekit/vpn/LocalAdminController.kt) | 策略快照与窗口 |
| [ProfileStore.kt](../../vpn/src/main/kotlin/app/tekit/vpn/ProfileStore.kt)、[MihomoConfigStore.kt](../../vpn/src/main/kotlin/app/tekit/vpn/MihomoConfigStore.kt)、[UiAssets.kt](../../vpn/src/main/kotlin/app/tekit/vpn/UiAssets.kt)、[MihomoRules.kt](../../vpn/src/main/kotlin/app/tekit/vpn/MihomoRules.kt) | profile、配置树、静态资源和域名规则 |
| [MihomoCore.kt](../../mihomo/src/main/kotlin/app/tekit/mihomo/MihomoCore.kt)、[kernel.go](../../mihomo/src/main/go/kernel.go) | JNI 与原生内核 |
| [PrimaryRuntime.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt), [PrimaryVpn.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt) and [ProfileVpnPolicy.kt](../../app/src/main/kotlin/app/tekit/vpn/ProfileVpnPolicy.kt) | Saved VPN intent and per-user platform policy |

Android 平台约束见 [状态 Primitive](../primitives/05-state.md)、[桥接 Primitive](../primitives/10-bridge.md) 和 [Rewriter Primitive](../primitives/11-rewriter.md)。
