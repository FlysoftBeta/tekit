# Bridge 实现

Daemon 通过 App 的 ContentProvider 交付服务 Binder。App 通过该 Binder 发起通用 RPC 或调用类型化接口。通用方法、JSON 和错误码见 [protocol.md](protocol.md)，平台约束见 [Bridge primitive](../primitives/10-bridge.md) 和 [Provider primitive](../primitives/01-provider.md)。

## 连接方向与会话

Daemon 通过 `IActivityManager.getContentProviderExternal` 打开目标用户的 `BRIDGE_AUTHORITY`。两条连接各自维护 Provider Binder 的死亡监听。

| 连接 | Provider 所在用户与应答用户 | Daemon 发布的会话 |
| --- | --- | --- |
| Primary (Managed Profile) | Daemon 的 managed target | `session` |
| Companion (Main User) | 用户 0 | `companionSession` |

Daemon 在发布 Primary 会话、完成 `firstSession` 并建立包服务、安装器和 Ensure 资源后启动 Companion 连接。Daemon 在未收到有效应答时每 1 秒重试，连接后等待 Provider Binder 死亡或重连请求。App 侧 `DaemonRegistry` 记录当前 Daemon Binder 并按顺序通知变更。交接期间，Registry 保留被替换的存活绑定，供当前绑定死亡时选用。

## Attach 请求

Provider 对 `attach` 和 `resolveOwner` 均检查 Binder 调用 UID 为 `SYSTEM_UID`。它只支持这两个方法。

| Bundle 字段 | 类型 | 含义 |
| --- | --- | --- |
| `daemon` | Binder | `IDaemonService` |
| `protocolVersion` | Int | 必须等于 `Endpoints.PROTOCOL_VERSION` |
| `pid` | Int | Daemon 进程 ID，必须大于 0 |
| `uid` | Int | Daemon UID，必须等于 Binder 调用 UID |

Provider 校验 Bundle 和 Binder 后，在 `DaemonRegistry.attaching` 作用域内登记绑定并生成回复。App 通过 `isAttaching()` 跟踪正在进行的连接。首轮回复需要计算 APK 摘要，App 会延长等待。

## Attach 回复

| Bundle 字段 | 类型 | 含义 |
| --- | --- | --- |
| `packageManager` | Binder | `IPackageManager` |
| `packageInstaller` | Binder | `IPackageInstaller` |
| `windowManager` | Binder | `window` 服务 |
| `activityTaskManager` | Binder? | `activity_task` 服务，Android 9 可缺省 |
| `usageStatsManager` | Binder | `usagestats` 服务 |
| `nativeLibraryDir`、`primaryAbi` | String | 兼容连接的空字符串 |
| `appUid`、`userId` | Int | App UID 和所属用户 |
| `packageName` | String | App 包名 |
| `sourceDir` | String | 已安装 APK 路径 |
| `processSourceDir` | String? | Provider 创建时捕获的运行中 APK 路径，可缺省 |
| `versionCode`、`versionName` | Int、String | 已安装 App 版本 |
| `signature`、`md5` | String | 签名证书字节的 MD5 与已安装 APK 的 MD5 |
| `size` | Long | 已安装 APK 字节数 |
| `session` | Long | 每个 App 进程的正数会话标识 |
| `protocolVersion` | Int | 协议版本 |

Provider 按 APK 路径和大小在进程内复用文件摘要。Daemon 从回复建立 `AppSession`。其中 `packageManager`、`packageInstaller`、`windowManager`、`usageStatsManager`、`packageName`、`sourceDir`、`versionCode`、`versionName`、`signature`、`md5` 和 `size` 为必填项，`appUid` 需大于等于 0，`userId` 须等于预期用户。`activityTaskManager` 和 `processSourceDir` 可缺省。回复中的 `session`、`protocolVersion` 和兼容空字符串由 Provider 提供，版本检查使用 attach 请求中的字段。缺少必填项或用户不匹配时，Daemon 按 `PROTOCOL` 处理并继续重试。

交接时，`AppBridge.announce` 在取得实例锁前向 Primary 交付 Binder，间隔 200 毫秒重试，调用窗口为 30 秒。它返回 `ANSWERED`、`PERSISTENT` 或 `NO_ANSWER`。若回复显示运行中 APK 已被替换，普通进程最多结束一次后重试，persistent 进程由 Daemon 取得锁后重建。只有正式连接循环发布会话。交接流程见 [daemon.md](daemon.md)。

## 通用调用与权限

Daemon 以 Binder UID 匹配已发布会话。只匹配 Primary 得到 `PRIMARY`，只匹配 Companion 得到 `COMPANION`，同时匹配或均未匹配得到 `PERMISSION_DENIED`。Primary 可调用全部通用方法，`dock.open` 专属于 Companion。Companion 的通用调用仅限 `system.hello`、`system.status`、`dock.open`，文件调用返回 `PERMISSION_DENIED`。

`DaemonServer` 先等待首个 Primary 会话，最长 20 秒，再校验调用角色、方法名、方法权限和文件描述符。需要独占的方法最多等待 5 秒，未取得独占时返回 `UNAVAILABLE`。之后解析参数、调用处理器，关闭通用调用接收的描述符，再发送回调。Companion 的 Dock 跳转只在限定窗口重试 `UNAVAILABLE`、`DISCONNECTED` 和 `PERMISSION_DENIED`。每次 `dock.open` 仍需满足调用角色和固定目标校验。

`DaemonClient` 使用 `WireJson` 编码参数和解码结果。回调最多交付一次结果。通用调用默认等待 30 秒，Binder 死亡返回 `DISCONNECTED`，未收到回复返回 `TIMEOUT`，错误帧保留原始错误码。发送端在调用结束后关闭自己的文件描述符副本。

## AIDL 接口

`IDaemonService` 按以下顺序声明事务。类型化接口各自校验调用角色，与通用 `Handlers` 的方法表及独占机制分别执行。

| 顺序 | 方法 | 回复 | 授权 |
| --- | --- | --- | --- |
| 1 | `oneway call(method, paramsJson, callback)` | 一次回调帧 | 按通用方法权限 |
| 2 | `oneway callWithFile(method, paramsJson, in fd, callback)` | 一次回调帧 | Primary |
| 3 | `oneway callWithFiles(method, paramsJson, in fd[], callback)` | 一次回调帧 | Primary |
| 4 | `String openTaskSnapshot(taskId, out fd[1])` | 编码帧和数组中的描述符 | Primary |
| 5 | `oneway startLogStream(in fd, callback)` | 流结束帧 | Primary |
| 6 | `oneway startDmesgStream(in fd, callback)` | 流结束帧 | Primary |
| 7 | `oneway startLogcatDump(in fd, callback)` | 流结束帧 | Primary |
| 8 | `oneway offerCompanionTun(token, in fd, callback)` | 一次回调帧 | Companion |
| 9 | `String takeCompanionTun(out fd[1])` | `CompanionTunTake(token)` 结果帧和描述符 | Primary |
| 10 | `oneway withdrawCompanionTun(callback)` | 一次回调帧 | Primary 或 Companion |
| 11 | `String resolveCompanionOwner(protocol, sourceIp, sourcePort, targetIp, targetPort)` | 包名或 `null` | Primary，且 Companion 已连接 |

`IDaemonCallback.onFrame(frame)` 是 `oneway`，携带编码后的 `response` 或 `failure`。缺少回调时 Daemon 丢弃请求并关闭已接收的描述符。同步返回描述符的事务要求长度为 1 的输出数组，接收方关闭返回的描述符。

任务快照成功帧的 `id` 为 0、结果为空。工作线程将质量 85 的 JPEG 写入管道。快照缺失返回 `NOT_FOUND`。客户端在专用线程等待 3 秒，超时后停止该进程后续的快照读取。

日志事务对应持续 logcat、一次 dmesg 和一次 logcat dump。收到有效调用后，`LogStreams` 接管 Daemon 端 sink，复制输出、关闭描述符并等待子进程结束，最后交付一帧。App 在 Binder 调用返回后关闭该 sink 的 App 端副本。

## Companion TUN

`CompanionTun` 最多持有一个描述符及其 token。首次 offer 保存描述符和 token。同 token 的 offer 关闭收到的副本并沿用所持描述符，不同 token 的 offer 替换描述符并关闭被替换项。take 返回所持描述符的新副本及 token，保留 Daemon 的描述符供后续调用。withdraw 和 close 关闭并清空所持描述符，多次调用结果一致。

空 token 的 offer 返回 `BAD_REQUEST`。没有所持 TUN 时 take 返回 `NOT_FOUND`，非法 token 或畸形结果按 `PROTOCOL` 处理。客户端通过专用线程等待 take，3 秒超时后该进程后续 take 返回 `TIMEOUT`。Companion 的转发服务每 5 秒重新 offer，停止时 withdraw。Primary 的 VPN 核心在启动前获取租约，运行时每 2 秒轮询并按 token 决定保留、挂载、替换或卸载。见 [vpn-runtime.md](vpn-runtime.md)。

## 连接归属查询

Primary 的 mihomo 核心对 `companion-tun` 入站使用 `DaemonCompanionOwnerBridge`。Daemon 校验角色与 Companion 会话后，向用户 0 的 Provider 调用 `resolveOwner`，传入协议、源地址和端口、目标地址和端口。Companion 通过自己的 `ConnectionOwners` 解析，已知时以 `owner` 字段返回非空包名。

无效参数、权限拒绝、Companion 不可用、查询失败和未知归属统一表现为未知，查询范围固定为用户 0。Provider 在进程内复用 `ConnectionOwners`，包变更会清空其 UID 到包名缓存。客户端在专用线程等待 5 秒，超时后的查询返回 `null`。

## 升级与代码入口

- AIDL 新事务追加到接口末尾。同步描述符调用保留长度为 1 的数组。
- Attach Bundle 与 RPC 版本变化需要协调发布。新增必填键需要双方同时支持。
- 新通用方法需要匹配的 `Methods`、序列化器和处理器。需要独占时更新 `MutatingMethods`。Companion 方法白名单、专属方法集和类型化角色矩阵分别维护。
- 通用文件调用由双方各自关闭收到或持有的副本。跨调用存活的描述符在返回前交给 `LogStreams` 或 `CompanionTun`。

| 路径 | 职责 |
| --- | --- |
| [BridgeProvider.kt](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt)、[DaemonRegistry.kt](../../app/src/main/kotlin/app/tekit/DaemonRegistry.kt) | App 端接入、回复、Binder 和归属查询 |
| [DaemonClient.kt](../../app/src/main/kotlin/app/tekit/DaemonClient.kt) | App 端 RPC、超时和描述符生命周期 |
| [AppBridge.kt](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt)、[AppBridgeTargets.kt](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeTargets.kt)、[AppSession.kt](../../daemon/src/main/kotlin/app/tekit/daemon/AppSession.kt) | Daemon 端连接、预期用户、回复校验及会话 |
| [DaemonServer.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt)、[SessionAccess.kt](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) | 调度、独占、权限与类型化接口 |
| [CompanionTun.kt](../../daemon/src/main/kotlin/app/tekit/daemon/CompanionTun.kt)、[CompanionOwnerLookup.kt](../../daemon/src/main/kotlin/app/tekit/daemon/CompanionOwnerLookup.kt) | TUN 持有和归属查询 |
| [IDaemonService.aidl](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl)、[IDaemonCallback.aidl](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl) | Binder 事务 |
