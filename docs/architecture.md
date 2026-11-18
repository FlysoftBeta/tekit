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

- App 暴露 exported 的 `ContentProvider`（authority `app.tekit.bridge`）。eng 通过隐藏 API（`IActivityManager.getContentProviderExternal` + `IContentProvider.call`）调用其 `attach` 方法，extras 里放 eng 的 `IEngService` Binder。Provider 只接受调用方 UID 为 0 或 2000 的 `attach`。
- eng 在调用 `attach` 之前从 `ContentProviderHolder.info.applicationInfo.uid` 取得 App UID（Provider 在 `attach` 内就会回调 `setListener`），`IEngService` 只服务这个 UID 的调用方，其余返回 `PERMISSION_DENIED`。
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

## App 侧 VPN

VPN 是运行在 App 进程里的"App 侧 daemon"，由 App 自己管理，不在 eng 的拓扑快照里；App 的拓扑页把它作为 App 侧节点与 eng 快照并列显示。只有设置 Always-on 这类系统级操作经 eng 完成。

### 数据路径

```
其他 App 流量 ─► TUN (VpnService) ─► mihomo (gVisor 栈 + 规则)
                                         ├─ 命中 MITM 域名 ─► tekit-mitm (http 出站) ─► MitmServer 127.0.0.1:<随机端口>
                                         │                                              ├─ mock / reject / handler：本地应答
                                         │                                              └─ passthrough：直连源站
                                         └─ 其余 ─► 订阅里的规则与代理 / DIRECT
```

- mihomo（Clash Meta）用 Go 编成 `libmihomo.so`，在 App 进程内运行，直接接管 VpnService 的 TUN fd（`tun.file-descriptor`）。协议栈只有这一套；没有订阅时也运行，此时规则只有 MITM 分流和 `MATCH,DIRECT`。
- App 自身永远不经过 VPN（`addDisallowedApplication(自己)`；允许名单模式下自己本来就不在名单里），所以进程内 mihomo 的出站连接、MitmServer 的直连都不会回环，不需要 `protect()`。
- 开启 sniffer（TLS/HTTP），域名规则在客户端直接连 IP 时也能命中；DNS 走 mihomo（fake-ip，`dns-hijack any:53`）。
- TUN：`172.19.0.1/30`、`fdfe:dcba:9876::1/126`，路由 `0.0.0.0/0`、`::/0`，DNS `172.19.0.2`，MTU 9000。

### MITM 路由表

- 路由表与证书都写在代码里（`mitm` 模块的 `BuiltinMitm`）：`Route(host, path, action)`，`action` 为 `Mock`、`Reject`、`Handler`、`Passthrough`；第一个命中者生效，无命中即 passthrough。语义与参考实现 `proxy.js` 一致（glob，`*` 匹配任意串，主机名不区分大小写）。
- 证书按域名配置：`CertEntry(hostPattern, pemResource)`，PEM 内含证书链和 PKCS#8 私钥，随 APK 打包；按 SNI 选证书，未命中用默认证书。目标设备信任这些证书，因此不做 CA 签发；当前证书是自签的占位。
- MitmServer 是 127.0.0.1 上的 HTTP CONNECT 代理（mihomo 的 `http` 出站总是用 CONNECT）。CONNECT 之后看首字节：TLS ClientHello 则按 SNI 终结 TLS（ALPN 只给 `http/1.1`），否则按明文 HTTP 处理；之后逐个请求匹配路由。passthrough 用 OkHttp 请求源站（上游自动协商 h2），剥掉逐跳头后流式回传。Upgrade（WebSocket）请求回 502，暂不支持。
- passthrough 直连源站，不回到订阅的代理；需要经代理出站时再扩展 mihomo 侧的子规则。
- App 的 network security config 允许明文：passthrough 会从 App 进程直接向 http 源站转发。

### mihomo 配置合成

Go 侧拿到用户 profile（订阅 YAML 原文）和 `CoreOverrides`，合成最终配置；合成规则只在 Go 侧这一处：

- 删除 profile 中的 `tun`、`port`/`socks-port`/`mixed-port`/`redir-port`/`tproxy-port`、`listeners`、`external-controller*`、`external-ui*`、`secret`、`interface-name`、`routing-mark`。
- 写入 `tun`（enable、gvisor、file-descriptor、`auto-route: false`、`auto-detect-interface: false`、`dns-hijack: [any:53]`）、sniffer、`external-controller`/`secret`/`external-ui`；profile 没有 `dns` 时写入 fake-ip 的默认 DNS。
- `proxies` 追加 `{name: tekit-mitm, type: http, server: 127.0.0.1, port: mitmProxyPort}`；`rules` 前置 `<mitmRule>,tekit-mitm`，之后接 profile 的规则，profile 没有规则时补 `MATCH,DIRECT`。
- 主机模式到规则：`*.a.com` → `DOMAIN-SUFFIX,a.com`；不含 `*` → `DOMAIN,<host>`；其他含 `*` 的模式 → `DOMAIN-WILDCARD,<pattern>`。由 `vpn` 模块渲染，Go 侧只拼目标。

### 控制面板与订阅

- yacd 静态文件随 APK 打包，首次启动解压到 `files/mihomo/ui`，由 mihomo 的 `external-ui` 在 `/ui` 提供；控制器监听 `127.0.0.1:9097`，secret 每次启动随机生成。App 用 WebView 打开 `http://127.0.0.1:9097/ui/?hostname=127.0.0.1&port=9097&secret=<secret>`。
- 订阅是一份 YAML 文本，存 `files/mihomo/profile.yaml`，App 内用简易文本编辑器编辑；保存前用 `MihomoCore.validate` 校验，VPN 运行中保存会用新配置重启内核。

### 生命周期与 Always-on

- `VpnController`（App 进程单例）是 VPN 状态的唯一所有者：`Stopped`、`Starting`、`Running(controller, secret, mitmPort)`、`Failed(message)`。启动顺序 MitmServer → `Builder.establish()` → `detachFd` 交给 mihomo；停止按相反顺序，`MihomoCore.stop()` 负责关闭 TUN fd。
- 分应用：`ALL`、`ALLOW`（只代理名单内应用）、`DISALLOW`（名单内应用不走 VPN），设置持久化在 App 内。
- 系统以 Always-on 拉起服务（`onStartCommand` 收到 `VpnService.SERVICE_INTERFACE`）或用户在 App 里启动时，都按保存的设置启动；`onRevoke` 停止。服务以 `specialUse`（子类型 `vpn`）类型前台运行。
- Always-on 由 eng 自己执行：`eng.setAlwaysOnVpn` 先用 appops 授予 `ACTIVATE_VPN`（免去 VpnService 授权对话框），再通过隐藏 API `IVpnManager.setAlwaysOnVpnPackage` 设置 Always-on、lockdown 与 lockdown 放行名单；`eng.getAlwaysOnVpn` 读回当前值。`IVpnManager` 的这些调用（含读取）要求签名权限 `CONTROL_ALWAYS_ON_VPN`，shell uid 没有、root 可以通过，所以只在 ROOT 模式可用，ADB 模式返回 `UNSUPPORTED_MODE`。
- 被否决：放在 adb daemon 里执行——Android 16 上 shell 调用被 `SecurityException` 拒绝；只写 `Settings.Secure` 的 `always_on_vpn_app`——系统只在开机/切换用户时读取，不立即生效。ADB 模式或权限不足时，App 提供打开系统 VPN 设置页的手动入口。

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
- `mitm`（Kotlin/JVM）：路由表、内置路由与证书、MitmServer。依赖 OkHttp。
- `mihomo`（Android library）：Go 源码（`src/main/go`）编成各 ABI 的 `libmihomo.so`，Kotlin 门面 `MihomoCore`。需要 Go 与 NDK。
- `vpn`（Android library）：VpnService、`VpnController`、分应用与订阅存储、yacd 资源。
- `app`（Compose）：`implementation(bridge, vpn)`、`runtimeOnly(daemon)`。App 代码在编译期看不到 daemon 内部，daemon 类只是随 APK 打包供 `app_process` 加载。

## App

单 Activity Compose，三个页签（拓扑 · 能力 · VPN），VPN 页签另有两个全屏子页（面板、订阅）：

- **拓扑**：eng 连接状态与模式；按父子关系缩进的节点树，每个节点显示角色、状态、pid/uid、detail。eng 未连接时显示说明（eng 需由外部入口启动）。下方"App 侧"一节显示 VPN 节点（来自 `VpnController`，与 eng 是否连接无关）。
- **能力**：每个能力一张卡片，结果（成功值或错误码 + 是否可能已执行）显示在卡片内。
  - 全部 ping：各节点往返耗时。
  - 查 UID：包名 → UID（经 adb）。
  - cmdsrv：启动 / 停止。
  - cmdsrvpriv：包名 → 打开 / whoami / 关闭。
  - 文件：包名 + 路径 + 内容 → 写入 / 读取（路径默认 `/data/data/<包名>/files/tekit-demo.txt`）。

- **VPN**：
  - 状态：启动 / 停止。启动前请求通知权限（拒绝不阻止启动），`VpnService.prepare` 需要授权时先走系统授权页。
  - 分应用：全部 / 仅允许名单 / 排除名单，应用从可搜索的启动器应用列表中选，立即保存；运行中修改提示重启生效。
  - Always-on：显示当前值，lockdown 开关与放行名单，"设为 Always-on" / "关闭"经 eng（仅 ROOT 模式）；"手动设置"始终可用，打开系统 VPN 设置页。
  - 面板：VPN 运行时用 WebView 打开 yacd。
  - 订阅：等宽全屏编辑器，保存前由 mihomo 校验，错误原文显示在编辑器上方；有未保存修改时返回需确认。

状态归 `EngConnection`（Binder、listener、最新快照）与 `VpnController`（VPN 状态）所有，UI 通过 `StateFlow` 读取不可变状态。
