# 系统架构

tekit 由一个 Jetpack Compose App、一个管理设备与应用的 server、一个 host 侧 boot installer 和若干不同权限级的 daemon 组成。`eng` 与 `adb` 是 APK 内的 Kotlin 代码，用 `app_process -Djava.class.path=<apk> /system/bin <MainClass>` 运行；`cmdsrv` 与 `cmdsrvpriv` 是 APK asset 里的 **静态 C 可执行文件**，由 boot installer 从 APK 提取并推送到 `/data/local/tmp/tekit-cmdsrv` 后运行，不依赖 ART/APK。本文定义 daemon 拓扑、通信方式、生命周期与错误模型；各 daemon 的具体 hack 能力不在这里展开。

## 产品组成

| 组件 | 运行位置 | 职责 | 文档 |
| --- | --- | --- | --- |
| App | 目的机 | 用户界面；激活 eng；应用目录、接入与 APK 管理；代理配置 | 本文「App」 |
| server | 后台（Node） | 设备按 SN 注册、设备配置、应用目录与 APK 分发；唯一拥有 APK | [server](server.md) |
| boot installer | host（Node） | 通过 adb 注册设备、从 server 拉 APK、推送 APK/配置/启动脚本、启动 adb daemon、在工程模式里启动 eng | [引导安装与激活](bootstrap.md) |
| boot network | host/外部代理（Node） | 只 mock/reject MDM 云端接口；不提供 APK，eng 不执行 iptables | [引导安装与激活](bootstrap.md) |
| eng-network | 目的机 eng 进程 | bootstrap 期间在 loopback 提供已推送的 APK，MDM 下载地址指向本地 | [引导安装与激活](bootstrap.md) |

产品链路：`server` 拥有 APK 与配置 → `boot installer` 注册设备、从 server 拉 APK、推到目的机并启动 eng → eng 在本地 loopback 提供 APK、把自己写进 MDM 数据库，用户从 MDM 商店手动安装 → App 接管，从 server 拉应用目录，用户选择接入的应用后由 eng 写 MDM 数据库 → 之后 MDM 应用的下载与云端请求由 App 的 Always-on VPN + MITM 处理。MDM 数据库写入与代理细节见 [MDM 接入、应用管理与代理](mdm.md)。

## 进程与角色

| 角色 | 运行身份 | 由谁拉起 | 与谁通信 | 能力 |
| --- | --- | --- | --- | --- |
| `eng` | 工程模式 App 进程 uid 1000；`adb shell` 启动时 uid 2000，仅用于调试；root shell 启动时 uid 0 | App 的 Accessibility 激活，或 boot installer | App、adb、cmdsrv | 决策与生命周期中心；固定的一组 RPC |
| `adb` | shell (uid 2000) | boot installer，或调试时手动 | eng | `PackageManager` 查询；shell 侧的调试入口 |
| `cmdsrv` | root，静态 C | eng 经工程模式的 `cmd_skt` | eng、各 cmdsrvpriv | 管理 cmdsrvpriv；UID 由 eng 解析后随 `OPEN` 传入 |
| `cmdsrvpriv` | setuid 到目标包 UID，静态 C | cmdsrv（fork/exec 同一二进制） | cmdsrv | 按目标 UID 读写已存在的文件、读写 MDM 数据库 |

没有 ROOT/ADB 工作模式。eng 的 uid 由启动方式决定，所有能力都是固定的 RPC 方法；某个方法当前 uid 做不到时返回系统给出的错误（通常是 `PERMISSION_DENIED`），不做模式判断，也不自动换身份。`eng` 必须在线，它是唯一的决策者：App 只和 eng 说话，eng 决定何时需要哪个 daemon、把请求编排到哪条链路上。`adb` 可以不在线，eng 视其为可选成员。

## 权限链

```
工程模式 App（uid 1000；adb shell 调试为 2000，root shell 为 0）
  └─ /data/local/tmp/tekit-eng（app_process，脚本由 boot installer 写入）
       └─ eng ── abstract "cmd_skt" ──> 工程模式命令服务（root）
            └─ cmdsrv（root，静态 C，abstract "tekit-cmdsrv"）
                 └─ fork/exec /data/local/tmp/tekit-cmdsrv --priv <pkg> <uid>
                      └─ cmdsrvpriv（setuid 到目标 UID，静态 C）
```

- eng 不直接 fork cmdsrv，也不假设自己拥有完整 root 权限。它连接工程模式的 abstract socket `cmd_skt`，发送一条启动 cmdsrv 的 shell 命令行；命令服务在自己的特权上下文里执行它。实际实现见 `CmdSktLauncher`。
- cmdsrv 是静态二进制，cmd_skt 的域只需要能执行 `/data/local/tmp` 下的文件；不需要 execute `app_process`、读 APK 或初始化 ART。这是与 C 原型一致的最小要求。
- cmdsrv 以随机 token 校验唯一控制连接，只接受 uid 0、1000 或 2000 的对端。它不查 PackageManager：eng 用 PackageManager 解析目标包 UID，在 `OPEN` 里传入；cmdsrv 只校验 UID 是应用 UID 后 fork 出 cmdsrvpriv。
- cmdsrvpriv 启动后先 `setgid`/`setuid`，确认生效后才回 `PRIV_HELLO`。它只能执行 `priv.*` 操作：读写已经存在的文件、写两个 MDM 数据库；不能创建目录、不能列目录、不能新建文件。
- App 无法直接启动 adb daemon；但这不影响产品路径，因为 eng 的 `resolveUid` 直接查 PackageManager。adb daemon 只是调试与发现用的可选成员。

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

所有 daemon 间链路使用长度前缀帧；**eng↔cmdsrv 与 cmdsrv↔cmdsrvpriv 用紧凑二进制帧**（`NativeProtocol` / C `proto.c`），**App↔eng 与 eng↔adb 用 `protocol` 的 JSON 帧**。App 的请求方法名、参数、结果和错误与 socket 链路保持同一套 DTO；eng 的 `Handlers` 分发表处理 Binder 与 adb 来源。

### 帧协议

App↔eng、eng↔adb 使用 `protocol` 的 JSON 帧：

- 帧：4 字节大端长度 + UTF-8 JSON，单帧上限 1 MiB。
- JSON 严格：`classDiscriminator = "type"`，不忽略未知字段，数据类不带默认值（所有字段必需），`null` 显式编码。
- 帧类型：`hello`、`hello_ack`、`request`、`response`、`failure`、`event`。
- 每条链路先握手：发起连接的一方（父/上级）发 `hello{role, protocolVersion, pid, uid, token}`，接受方校验后回 `hello_ack{role, pid, uid}`；拒绝时回 `failure{id=0}` 并断开。握手 5 秒超时。
- 握手后双向对等：任一方可发 `request`（带自增 `id`），对方回 `response` 或 `failure`；`event` 单向通知，无回复。
- 方法用 `Method<P, R>`（名称 + 参数/结果 serializer）定义在 `protocol` 的 `Methods`，事件用 `EventType<P>` 定义在 `Events`。方法名带角色前缀：`eng.*` 面向 App，`adb.*` 是 adb 的能力，`ping`、`shutdown` 所有 daemon 都实现。

eng↔cmdsrv、cmdsrv↔cmdsrvpriv 使用紧凑二进制帧（`NativeCmdSrv` / `cpp/proto.c`）：4 字节大端长度 + 1 字节类型 + 请求 id + 操作码/字段；字符串为 `u16` 长度 + UTF-8，blob 为 `u32` 长度 + 字节。C 侧不解析 JSON。控制帧类型为 `HELLO`、`HELLO_ACK`、`REQUEST`、`RESPONSE`、`ERROR`、`EVENT`，priv 帧为 `PRIV_HELLO`、`PRIV_REQUEST`、`PRIV_RESPONSE`。错误码与 `ErrorCode` 按名称一一对应，不按消息文本分支。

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

- eng 启动 cmdsrv 时生成随机 token，把启动命令行经 abstract socket `cmd_skt` 交给工程模式命令服务。命令服务以 root 执行 `/data/local/tmp/tekit-cmdsrv --token <token>`，cmdsrv 被 init 收养，不是 eng 的子进程。
- cmdsrv 创建 abstract socket `tekit-cmdsrv` 并 listen。bind 失败说明已有实例，退出。只接受 uid 0/1000/2000 的对端，且 `HELLO.token` 必须等于自己的 token。
- eng 每 200 ms 尝试连接，10 秒内握手不成功则判定启动失败（`TIMEOUT`）。cmdsrv 10 秒内没有等到合法的控制连接则自行退出。
- cmdsrv 只有一个控制连接；该连接断开（eng 退出或崩溃）时，cmdsrv 关闭全部 cmdsrvpriv 后退出。这就是"附属顺从主 daemon 生命周期"的实现：附属方以链路存续作为存活条件，不依赖父子进程关系。

### cmdsrv ↔ cmdsrvpriv

- cmdsrv 用 `fork` + `exec` 同一静态二进制的 `--priv <pkg> <uid>` 模式，socketpair 的父端留在 cmdsrv，子端 dup 到 stdin/stdout；不经过 `app_process`，不加载 APK。
- cmdsrvpriv 启动后先 `setgid`/`setuid` 到目标 UID 并确认生效，之后才发 `PRIV_HELLO{pid,uid,context}`；cmdsrv 校验 UID 与 `OPEN` 传入值一致。
- cmdsrv 把 `FORWARD` 里的不透明 blob 原样转给对应子进程，不解析 `priv.*` 操作；子进程回 `PRIV_RESPONSE` 或 `ERROR`。文件/MDM 操作都在子进程里完成。
- stdin EOF（cmdsrv 退出或主动关闭）即退出。cmdsrv 关闭一个 cmdsrvpriv 时先发 `PRIV_SHUTDOWN`，2 秒未退出则强杀。
- cmdsrv 以包名为键，每包最多一个 cmdsrvpriv。子进程退出时 cmdsrv 通过 `EVENT PRIV_EXIT` 把包名、pid、uid、exit code 报告给 eng；eng 用它更新拓扑。

## 生命周期

### 节点状态

eng 是拓扑状态的唯一所有者（`Supervisor`），对外只发布不可变的 `TopologySnapshot{revision, nodes}`。每个节点：`NodeStatus{id, role, parent, state, pid, uid, detail}`，`id` 为 `eng`、`adb`、`cmdsrv` 或 `priv:<package>`。

`NodeState`：`OFFLINE`、`STARTING`、`ONLINE`、`STOPPING`、`FAILED`。

| 节点 | 状态流转 |
| --- | --- |
| eng | 始终 `ONLINE` |
| adb | `OFFLINE` ⇄ `ONLINE`（握手成功 / 链路断开） |
| cmdsrv | `OFFLINE` → `STARTING` → `ONLINE` → `STOPPING` → `OFFLINE`；启动失败或意外断开 → `FAILED`（`detail` 写原因），下次需要时重新拉起 |
| priv:pkg | `OPEN` 成功即 `ONLINE`；cmdsrv 的 `EVENT PRIV_EXIT` 或 eng 主动关闭时移除；cmdsrv 离线时其下节点全部移除 |

每次变化 `revision` 加一并推送 `eng.topology` 事件给 App。

### 编排

App 发起的复合操作由 eng 编排，失败在第一步停下并原样返回该步的错误码：

- `eng.mdmUpsert / eng.mdmRemove / eng.mdmPackages`：对两个 MDM 包分别 `cmdsrv.openPriv(package)`（已存在则复用）→ `cmdsrv.forward(package, priv.mdm*)`，eng 合并两次结果。一个 cmdsrvpriv 只 setuid 到某个包，因此只能访问该包自己的数据库。
- `eng.writeFile / eng.readFile / eng.privWhoami` 同理，走同一个 `CmdSrvLink`（先 `OPEN(package, uid)`，再转发 `priv.*` blob）。
- 同一时刻只有一个 cmdsrv 启动过程；并发请求等待同一次启动的结果。

### 关闭顺序

eng 退出：断开 cmdsrv 链路 → cmdsrv 关闭全部 cmdsrvpriv → cmdsrv 退出；adb 链路断开后 adb 回到等待。eng 主动 `eng.stopCmdSrv` 时发送 `shutdown` 并等待链路关闭，状态经 `STOPPING` 回到 `OFFLINE`。

### 单实例

- eng：启动时 bind abstract socket `tekit-eng` 作为锁，失败即退出。
- adb：socket 路径可连通即退出。
- cmdsrv：abstract socket bind 失败即退出。

## Bootstrap 与激活

设备第一次安装时还没有 App，无法设置 VpnService。boot installer 注册设备、从 server 拉 APK，通过 adb 推送 APK、bootstrap 配置与启动脚本，启动 adb daemon，打开工程模式并触发 eng。eng 读取 `/data/local/tmp/tekit-bootstrap.json`，启动 loopback 上的本地 APK 服务，把自己写进两个 MDM 数据库，MDM 记录指向本地 APK。installer 看到 `MDM_WRITTEN` 后自动重启设备一次，等原 serial 的 adb 和 `sys.boot_completed`，重新启动 adb daemon 与 eng，然后轮询等待用户在 MDM 商店手动安装 App。APK 推送后，bootstrap 不再依赖 server。

App 安装并 attach 到 eng 后成为 source of truth：App 取走 bootstrap 配置，启动自己的 Always-on VPN；VPN 运行后 App 调 `eng.bootstrapComplete`，eng 把状态写成 `COMPLETE`。

之后 eng 掉线时，App 用 AccessibilityService 驱动 `com.sprd.engineermode` 的界面，重新执行 `/data/local/tmp/tekit-eng` 启动 eng；这条路径不启动 adb daemon。完整流程见 [引导安装与激活](bootstrap.md)。

## App 侧 VPN

VPN 是运行在 App 进程里的"App 侧 daemon"，由 App 自己管理，不在 eng 的拓扑快照里；App 的拓扑页把它作为 App 侧节点与 eng 快照并列显示。只有设置 Always-on 这类系统级操作经 eng 完成。

正式运行时，App 的 Always-on VPN 同时承担 eng-network 的 APK 分发与 network 的 MDM 过滤职责；`boot/network` 只在没有 App 的 bootstrap 阶段使用。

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

- 路由表在 `mitm` 模块的 `BuiltinMitm`：`Route(host, path, action)`，`action` 为 `Mock`、`Reject`、`Handler`、`Passthrough`；第一个命中者生效，无命中即 passthrough。语义与参考实现 `proxy.js` 一致（glob，`*` 匹配任意串，主机名不区分大小写）。
- MDM 控制接口：`api.changyan.com` 的 `/mdm/sendMessageV3`、`/mdm/checkCodeV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` 返回空成功体；`/mdm/dev/queryApplicationByConditionV7` 返回 403；`dcp.changyan.com` 的 `/dcp-upload/upload` 返回空成功体。
- APK 下载：`<download.host><pathPrefix><md5>.apk` 由 `BuiltinMitm.withApk` 注册，handler 从 `files/apps/<md5>.apk` 读文件返回，带 `Content-Length` 流式写出。
- 证书按域名配置：`CertEntry(hostPattern, CertSource.Pem)`，PEM 内含证书链和 PKCS#8 私钥；仓库里不提交证书，构建时从 `develop/release/cert/iflytek.pem` 注入 server 与 network。按 SNI 选证书，未命中用第一个证书。目标设备信任这些证书，因此不做 CA 签发。
- MitmServer 有 `CONNECT`（VPN 用）与 `TRANSPARENT`（外部 boot network 可用）两种模式。`CONNECT` 是 127.0.0.1 上的 HTTP 代理（mihomo 的 `http` 出站总是用 CONNECT）；`TRANSPARENT` 由外部重定向把目标流量转进来，从 ClientHello 的 SNI 或 HTTP Host 头取目标。两种模式共用 TLS 终结、路由与 passthrough。
- passthrough 用 OkHttp 请求源站（上游自动协商 h2），剥掉逐跳头后流式回传。Upgrade（WebSocket）请求回 502，暂不支持。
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
- 分应用：`ALL`、`ALLOW`（只代理名单内应用）、`DISALLOW`（名单内应用不走 VPN），设置持久化在 App 内。App 接入 server 后默认把 `vpnPackages` 填进 `ALLOW` 名单；用户改过就不覆盖。
- 系统以 Always-on 拉起服务（`onStartCommand` 收到 `VpnService.SERVICE_INTERFACE`）或用户在 App 里启动时，都按保存的设置启动；`onRevoke` 停止。服务以 `specialUse`（子类型 `vpn`）类型前台运行。
- Always-on 由 eng 执行：`eng.setAlwaysOnVpn` 先用 appops 授予 `ACTIVATE_VPN`（免去 VpnService 授权对话框），再通过隐藏 API `IVpnManager.setAlwaysOnVpnPackage` 设置 Always-on、lockdown 与 lockdown 放行名单；`eng.getAlwaysOnVpn` 读回当前值。这些调用要求 uid 0 和签名权限 `CONTROL_ALWAYS_ON_VPN`；eng 以 shell 身份启动时返回 `PERMISSION_DENIED`，App 显示手动入口。
- 被否决：放在 adb daemon 里执行（Android 16 上 shell 调用被 `SecurityException` 拒绝）；只写 `Settings.Secure` 的 `always_on_vpn_app`（系统只在开机/切换用户时读取，不立即生效）。

## 错误模型

所有进程共用 `protocol` 的 `ErrorCode`，每个码声明 `mayHaveExecuted`：

| code | 可能已执行 | 含义 |
| --- | --- | --- |
| `UNAVAILABLE` | 否 | 目标 daemon 不在线 |
| `BAD_REQUEST` | 否 | 参数不合法 |
| `UNKNOWN_METHOD` | 否 | 对端没有该方法 |
| `NOT_FOUND` | 否 | 目标对象不存在（如包名、文件、数据库） |
| `PERMISSION_DENIED` | 否 | 调用方或执行方无权限 |
| `PROTOCOL` | 否 | 握手失败、版本不符、帧非法 |
| `TIMEOUT` | 是 | 等待超时 |
| `DISCONNECTED` | 是 | 请求在途时链路断开 |
| `IO_ERROR` | 是 | 执行中 I/O 失败 |
| `INTERNAL` | 是 | 未预期的异常 |

- 处理器抛 `RpcException(code)` 即回 `failure`；其他异常一律转换为 `INTERNAL`。这是唯一的转换点。
- 经 eng 转发的错误保持原 code，不重新包装。跨两个 MDM 数据库的写入没有原子性：第二个库失败时返回 `IO_ERROR`（可能已执行），重试是幂等的。
- 不按消息文本分支，不做自动重试；adb 发现循环与 cmdsrv 启动握手等待属于发现/启动流程，不是错误重试。

## 运行环境约束

- App 的 `minSdk` 是 28（Android 9）。Android 9 的 `IActivityManager.getContentProviderExternal` / `IContentProvider.call` / `IUidObserver` 使用旧签名，`AppLink` 按 API 级别走旧重载；Android 12+ 走 4 参数与 `AttributionSource`。
- `cmd_skt` 的 SELinux 域对 tekit 的要求被压到最小：能执行 `/data/local/tmp/tekit-cmdsrv` 并让 root 子进程 `setuid`。这是兼容性边界：受支持机型的 `cmd_services` 必须允许搜索 `/data/local/tmp` 并执行该文件；不满足的 ROM 无法使用 cmdsrv。静态二进制不依赖动态链接器、ART、APK 或 dalvik-cache。
- 如果 `cmdsrv` 用 Kotlin/app_process，同一域还必须允许 execute `app_process`、读 APK、初始化 ART（dex/oat/JIT），这些不是原型要求，也没有真机证据；因此受权限约束的 `cmdsrv`/`cmdsrvpriv` 保持 C，不随着 App 的 Kotlin 化而改变。
- `eng` 仍必须用 `app_process`，因为它要使用 Binder 与 `ContentProvider` 和 App 通信；正常路径由工程模式的 root shell 拉起，和 `cmd_skt` 的命令服务不是同一个域。若真机上该 root shell 也不能执行 `app_process`，整个 App↔eng 通信方案需要重新设计，而不是只换 daemon 语言。
- `cmdsrvpriv` 的数据库访问权限由 `setuid` 后保留的 SELinux 域决定；C 与 Kotlin 在这点上相同。C 的优势是去掉了 setuid 之后才加载 ART/SQLite 类的额外失败点，并直接复用原型的 sqlite3 代码。

## 代码结构

`boot/` 是 pnpm workspace，三个独立的 Node.js 项目；配置只读 `data/config/*.json`，不接受命令行参数：

- `server`：设备注册、设备配置、目录、APK 分发；APK 只在 `data/server/apps` 里。
- `network`：外部 boot network，HTTP/HTTPS MITM、SNI 证书、MDM mock/reject；不提供 APK。
- `installer`：注册设备、从 server 下载 APK、通过 adb 推送并启动 eng。

`boot` 的发布由 Vite 打成 bundle，项目根 `node build.js all` 产出 `develop/release/out/tekit.tar.zst`（含 APK）；目标机只需要 Node.js，没有依赖安装。`data/` 与 `boot/`、发布包分离。

`android/` 是 Gradle 工程，只有 Android 侧使用 Kotlin：

- `protocol`（Kotlin/JVM）：角色、拓扑类型、`ErrorCode`、帧与编解码、`Methods`/`Events`、`FrameTransport`、`RpcPeer`、`Handlers`、握手、App 与 installer 共用的产品 DTO。只依赖 kotlinx serialization/coroutines，可在 JVM 上单测。
- `hidden-api`（Java，`compileOnly`）：隐藏框架 API 的编译桩（`ServiceManager`、`IPackageManager`、`IActivityManager`、`IContentProvider`、`IUidObserver`、`IVpnManager`、`SystemProperties` 等）。运行时使用设备上的真实类。
- `bridge`（Android library）：`IEngService` / `IEngListener` AIDL 与 Binder 侧的编解码辅助。App 和 eng 都依赖它。
- `daemon`（Android library）：`app.tekit.daemon.{common,eng,adb}` 的 Kotlin 代码（eng/adb 入口、bootstrap 与 `LocalApkServer`），以及 `src/main/cpp` 的静态 C `cmdsrv/cmdsrvpriv`（`main.c`、`cmdsrv.c`、`priv.c`、`mdm.c`、`proto.c`、`third_party/sqlite3.c`）。CMake 构建 arm64-v8a/x86_64 可执行文件，Gradle 复制到 assets；boot installer 从 APK 提取并推送到 `/data/local/tmp/tekit-cmdsrv`，eng 不负责部署。
- `mitm`（Kotlin/JVM）：路由表、内置 MDM 路由、APK 文件路由、证书加载、CONNECT/透明两种模式的 MitmServer。依赖 OkHttp。
- `mihomo`（Android library）：Go 源码（`src/main/go`）编成各 ABI 的 `libmihomo.so`，Kotlin 门面 `MihomoCore`。需要 Go 与 NDK。
- `vpn`（Android library）：VpnService、`VpnController`、设备配置存储、分应用与订阅存储、yacd 资源。
- `app`（Compose）：`implementation(bridge, vpn)`、`runtimeOnly(daemon)`。App 代码在编译期看不到 daemon 内部；eng/adb 的 Kotlin 类随 APK 打包供 `app_process` 加载，C 二进制作为 asset 随 APK 分发。

## App

单 Activity Compose，四个页签（拓扑 · 应用 · 能力 · VPN），VPN 页签另有两个全屏子页（面板、订阅）：

- **拓扑**：eng 连接状态与 uid；按父子关系缩进的节点树，每个节点显示角色、状态、pid/uid、detail。eng 未连接时显示激活卡片：启用无障碍、开始激活、当前步骤/错误、手动启动命令与脚本说明。下方"App 侧"一节显示 VPN 节点（来自 `VpnController`，与 eng 是否连接无关）。
- **应用**：未配置时显示 server 地址输入与"注册设备"；已配置时显示 server/token/self 包、刷新目录、重新配置。目录里每个应用显示名称、包名、版本、大小、是否安装与"已接入"复选框。接入时先下载并校验 APK，再 `eng.mdmUpsert`；取消时 `eng.mdmRemove`。选入集合变化后提示需要重启，并提供重启按钮（经 eng）。bootstrap 未完成时显示阶段与"完成 bootstrap"。已接入集合的唯一来源是 `eng.mdmPackages`（两库交集）。
- **能力**：每个能力一张卡片，结果（成功值或错误码 + 是否可能已执行）显示在卡片内。
  - 全部 ping：各节点往返耗时。
  - 查 UID：包名 → UID。
  - cmdsrv：启动 / 停止。
  - cmdsrvpriv：包名 → 打开 / whoami / 关闭。
  - 文件：包名 + 路径 + 内容 → 写入 / 读取；只能修改已存在的文件，默认路径 `files/device.json`。
- **VPN**：
  - 状态：启动 / 停止。启动前请求通知权限（拒绝不阻止启动），`VpnService.prepare` 需要授权时先走系统授权页。
  - 分应用：全部 / 仅允许名单 / 排除名单，应用从可搜索的启动器应用列表中选，立即保存；运行中修改提示重启生效。
  - Always-on：显示当前值，lockdown 开关与放行名单，"设为 Always-on" / "关闭"经 eng；"手动设置"始终可用，打开系统 VPN 设置页。
  - 面板：VPN 运行时用 WebView 打开 yacd。
  - 订阅：等宽全屏编辑器，保存前由 mihomo 校验，错误原文显示在编辑器上方；有未保存修改时返回需确认。

状态归 `EngConnection`（Binder、listener、最新快照）、`ProductRuntime`（设备配置、bootstrap 交接）与 `VpnController`（VPN 状态）所有，UI 通过 `StateFlow` 读取不可变状态。
