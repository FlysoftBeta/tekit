# 系统架构

tekit 由一个 Jetpack Compose App 和若干不同权限级的 daemon 组成。daemon 全部是 APK 内的 Kotlin 代码，用 `app_process -Djava.class.path=<apk> /system/bin <MainClass>` 运行。本文定义 daemon 拓扑、通信方式、生命周期与错误模型；各 daemon 的具体 hack 能力不在这里展开。

## 进程与角色

| 角色 | 运行身份 | 由谁拉起 | 与谁通信 | 能力 |
| --- | --- | --- | --- | --- |
| `eng` | root（ROOT 模式）或 shell（ADB 模式） | 外部入口（不在范围内） | App、adb、cmdsrv | 决策与生命周期中心；对 App 提供全部操作 |
| `adb` | shell (uid 2000) | 外部入口（不在范围内） | eng | `PackageManager` 查包名 → UID |
| `cmdsrv` | root | eng（临时启动方式，非子进程） | eng、各 cmdsrvpriv | 管理 cmdsrvpriv |
| `cmdsrvpriv` | setuid 到目标包 UID | cmdsrv（子进程） | cmdsrv | 读写文件、报告身份 |

`eng` 必须在线，它是唯一的决策者：App 只和 eng 说话，eng 决定何时需要哪个 daemon、把请求编排到哪条链路上。`adb` 可以不在线，eng 视其为可选成员。

## 工作模式

模式由 eng 启动时按自身 UID 决定（0 → `ROOT`，2000 → `ADB`，其他 UID 拒绝启动），之后不变。模式决定每个角色在本次运行中的成员资格（`protocol` 的 `Modes.membership`）：

| 角色 | ADB 模式 | ROOT 模式 |
| --- | --- | --- |
| `eng` | REQUIRED | REQUIRED |
| `adb` | OPTIONAL | OPTIONAL |
| `cmdsrv` | UNAVAILABLE | ON_DEMAND |
| `cmdsrvpriv` | UNAVAILABLE | ON_DEMAND（每包一个） |

- OPTIONAL：eng 不负责拉起，只发现并连接；不在线时依赖它的操作返回 `UNAVAILABLE`。
- ON_DEMAND：需要时由上级 daemon 拉起，App 也可以显式启停。
- UNAVAILABLE：该模式下不存在，相关操作返回 `UNSUPPORTED_MODE`，不尝试启动。

新增模式只需要扩展这张表和 eng 的模式判定，链路代码不按模式分支。

## 通信拓扑

```
          ContentProvider + Binder
   App  <──────────────────────────>  eng ──── /data/local/tmp/tekit-adb-eng.sock ────  adb
                                       │
                                       │ abstract socket "tekit-cmdsrv"
                                       │
                                     cmdsrv ── stdio ── cmdsrvpriv(pkgA)
                                            └─ stdio ── cmdsrvpriv(pkgB)
```

所有 daemon 间链路使用同一套帧协议（`protocol` 模块）；App↔eng 经 Binder，但请求的方法名、参数、结果和错误与 socket 链路完全相同，eng 用同一个 `Handlers` 分发表处理两种来源。

### 帧协议

- 帧：4 字节大端长度 + UTF-8 JSON，单帧上限 1 MiB。
- JSON 严格：`classDiscriminator = "type"`，不忽略未知字段，数据类不带默认值（所有字段必需），`null` 显式编码。
- 帧类型：`hello`、`hello_ack`、`request`、`response`、`failure`、`event`。
- 每条链路先握手：发起连接的一方（父/上级）发 `hello{role, protocolVersion, pid, uid, token}`，接受方校验后回 `hello_ack{role, pid, uid}`；拒绝时回 `failure{id=0}` 并断开。握手 5 秒超时。
- 握手后双向对等：任一方可发 `request`（带自增 `id`），对方回 `response` 或 `failure`；`event` 单向通知，无回复。
- 方法用 `Method<P, R>`（名称 + 参数/结果 serializer）定义在 `protocol` 的 `Methods`，事件用 `EventType<P>` 定义在 `Events`。方法名带角色前缀：`eng.*` 面向 App，`adb.*`、`cmdsrv.*`、`priv.*` 是各 daemon 的能力，`ping`、`shutdown` 所有 daemon 都实现。

### App ↔ eng

- App 暴露 exported 的 `ContentProvider`（authority `app.tekit.bridge`）。eng 通过隐藏 API（`IActivityManager.getContentProviderExternal` + `IContentProvider.call`）调用其 `attach` 方法，extras 里放 eng 的 `IEngService` Binder。Provider 只接受调用方 UID 为 0 或 2000 的 `attach`，回传 App 自己的 UID。
- eng 记住 App UID，`IEngService` 只服务这个 UID 的调用方，其余返回 `PERMISSION_DENIED`。
- `IEngService.call(method, paramsJson)` 同步返回编码后的 `response`/`failure` 帧；App 在 IO 线程调用。`setListener(IEngListener)` 注册事件回调（oneway），eng 以此推送 `eng.topology` 快照。双方互相 `linkToDeath`。
- 何时推送 Binder：eng 启动时推送一次（会在后台拉起 App 进程）；之后通过 `IActivityManager.registerUidObserver` 观察 App UID，App 进程重新变为 active 且 eng 未持有存活的 listener 时再推送。

### eng ↔ adb

- adb 在 `/data/local/tmp/tekit-adb-eng.sock` 上 listen（文件在 shell 自己的目录里创建，root 连接 shell 的 socket 不受 SELinux 阻挡；反过来则不一定）。启动时若该路径能连通说明已有实例，直接退出；否则删除残留文件后 bind。
- adb 只接受对端 UID 为 0 或 2000 的连接，同一时刻只服务一个 eng 连接。
- eng 是发起方：adb 不在线时每 1 秒尝试连接一次，连接断开后回到这个发现循环。这是发现，不是错误重试。
- adb 不是 eng 的附属：eng 断开后 adb 回到 accept 等待下一个 eng。eng 可以发 `shutdown` 让它退出（App 的"停止 adb"）。

### eng ↔ cmdsrv

- eng 拉起 cmdsrv 时生成随机 token，经命令行传入。拉起方式在 `CmdSrvLauncher` 接口后面；当前实现用 `sh -c '… &'` 让进程脱离 eng（被 init 收养），不是子进程关系，后续可替换。
- cmdsrv 创建 abstract socket `tekit-cmdsrv` 并 listen。bind 失败说明已有实例，退出。只接受 UID 0 的对端，且 `hello.token` 必须等于自己的 token。
- eng 每 200 ms 尝试连接，10 秒内握手不成功则判定启动失败（`TIMEOUT`）。cmdsrv 10 秒内没有等到合法的控制连接则自行退出。
- cmdsrv 只有一个控制连接；该连接断开（eng 退出或崩溃）时，cmdsrv 关闭全部 cmdsrvpriv 后退出。这就是"附属顺从主 daemon 生命周期"的实现：附属方以链路存续作为存活条件，不依赖父子进程关系。

### cmdsrv ↔ cmdsrvpriv

- cmdsrv 用 `ProcessBuilder` 运行 `app_process … PrivMain --package <pkg> --uid <uid>`，子进程 stdin/stdout 即帧链路，stderr 由 cmdsrv 逐行转入日志。
- cmdsrvpriv 启动后先保存原始 stdout 作为链路输出，再把 `System.out` 重定向到 stderr，防止日志污染链路；然后 `setgid`/`setuid` 到目标 UID 并确认生效，之后才回 `hello_ack`。
- stdin EOF（cmdsrv 退出或主动关闭）即退出。cmdsrv 关闭一个 cmdsrvpriv 时先关它的 stdin，2 秒未退出则强杀；这是该子进程唯一的释放点。
- cmdsrv 以包名为键，每包最多一个 cmdsrvpriv。状态变化（STARTING / ONLINE / EXITED）以 `cmdsrv.privState` 事件报告给 eng。

## 生命周期

### 节点状态

eng 是拓扑状态的唯一所有者（`Supervisor`），对外只发布不可变的 `TopologySnapshot{mode, revision, nodes}`。每个节点：`NodeStatus{id, role, parent, state, pid, uid, detail}`，`id` 为 `eng`、`adb`、`cmdsrv` 或 `priv:<package>`。

`NodeState`：`OFFLINE`、`STARTING`、`ONLINE`、`STOPPING`、`FAILED`、`UNAVAILABLE`。

| 节点 | 状态流转 |
| --- | --- |
| eng | 始终 `ONLINE` |
| adb | `OFFLINE` ⇄ `ONLINE`（握手成功 / 链路断开） |
| cmdsrv | `OFFLINE` → `STARTING` → `ONLINE` → `STOPPING` → `OFFLINE`；启动失败或意外断开 → `FAILED`（`detail` 写原因），下次需要时重新拉起；ADB 模式恒为 `UNAVAILABLE` |
| priv:pkg | 由 cmdsrv 事件驱动：`STARTING` → `ONLINE`，`EXITED` 时从快照中移除；cmdsrv 离线时其下节点全部移除 |

每次变化 `revision` 加一并推送 `eng.topology` 事件给 App。

### 编排

App 发起的复合操作由 eng 编排，失败在第一步停下并原样返回该步的错误码：

- `eng.writeFile(package, path, content)`：adb `adb.resolveUid` → 确保 cmdsrv `ONLINE`（必要时拉起）→ `cmdsrv.openPriv(package, uid)`（已存在则复用）→ `cmdsrv.forward(package, priv.writeFile)`。
- `eng.readFile`、`eng.privWhoami` 同理。
- 同一时刻只有一个 cmdsrv 启动过程；并发请求等待同一次启动的结果。

### 关闭顺序

eng 退出：断开 cmdsrv 链路 → cmdsrv 关闭全部 cmdsrvpriv → cmdsrv 退出；adb 链路断开后 adb 回到等待。eng 主动 `eng.stopCmdSrv` 时发送 `shutdown` 并等待链路关闭，状态经 `STOPPING` 回到 `OFFLINE`。

### 单实例

- eng：启动时 bind abstract socket `tekit-eng` 作为锁，失败即退出。
- adb：socket 路径可连通即退出。
- cmdsrv：abstract socket bind 失败即退出。

## 错误模型

所有进程共用 `protocol` 的 `ErrorCode`，每个码声明 `mayHaveExecuted`：

| code | 可能已执行 | 含义 |
| --- | --- | --- |
| `UNAVAILABLE` | 否 | 目标 daemon 不在线 |
| `UNSUPPORTED_MODE` | 否 | 当前模式没有该角色 |
| `BAD_REQUEST` | 否 | 参数不合法 |
| `UNKNOWN_METHOD` | 否 | 对端没有该方法 |
| `NOT_FOUND` | 否 | 目标对象不存在（如包名） |
| `PERMISSION_DENIED` | 否 | 调用方或执行方无权限 |
| `PROTOCOL` | 否 | 握手失败、版本不符、帧非法 |
| `TIMEOUT` | 是 | 等待超时 |
| `DISCONNECTED` | 是 | 请求在途时链路断开 |
| `IO_ERROR` | 是 | 执行中 I/O 失败 |
| `INTERNAL` | 是 | 未预期的异常 |

- 处理器抛 `RpcException(code)` 即回 `failure`；其他异常一律转换为 `INTERNAL`。这是唯一的转换点。
- 经 eng 转发的错误保持原 code，不重新包装。
- 不按消息文本分支，不做自动重试；adb 发现循环与 cmdsrv 启动握手等待属于发现/启动流程，不是错误重试。

## 代码结构

`android/` 是唯一的 Gradle 工程：

- `protocol`（Kotlin/JVM）：角色、模式、拓扑类型、`ErrorCode`、帧与编解码、`Methods`/`Events`、`FrameTransport`、`RpcPeer`、`Handlers`、握手。只依赖 kotlinx serialization/coroutines，可在 JVM 上单测。
- `hidden-api`（Java，`compileOnly`）：隐藏框架 API 的编译桩（`ServiceManager`、`IPackageManager`、`IActivityManager`、`IContentProvider`、`IUidObserver` 等）。运行时使用设备上的真实类。
- `bridge`（Android library）：`IEngService` / `IEngListener` AIDL 与 Binder 侧的编解码辅助。App 和 eng 都依赖它。
- `daemon`（Android library）：`app.tekit.daemon.{common,eng,adb,cmdsrv,priv}`，四个 `Main` 入口。
- `app`（Compose）：`implementation(bridge)`、`runtimeOnly(daemon)`。App 代码在编译期看不到 daemon 内部，daemon 类只是随 APK 打包供 `app_process` 加载。

## App

单 Activity Compose，两个页签：

- **拓扑**：eng 连接状态与模式；按父子关系缩进的节点树，每个节点显示角色、状态、pid/uid、detail。eng 未连接时显示说明（eng 需由外部入口启动）。
- **能力**：每个能力一张卡片，结果（成功值或错误码 + 是否可能已执行）显示在卡片内。
  - 全部 ping：各节点往返耗时。
  - 查 UID：包名 → UID（经 adb）。
  - cmdsrv：启动 / 停止。
  - cmdsrvpriv：包名 → 打开 / whoami / 关闭。
  - 文件：包名 + 路径 + 内容 → 写入 / 读取（路径默认 `/data/data/<包名>/files/tekit-demo.txt`）。

状态归 `EngConnection`（Binder、listener、最新快照）所有，UI 通过 `StateFlow` 读取不可变状态。
