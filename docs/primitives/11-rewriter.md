# 11. Rewriter 服务器与证书

本地 rewriter 是“代理 + 终止 TLS + 按路由返回/改写”的一体件。设备侧由 Managed Primary 的
`TekitVpnService` core 模式在 CONNECT 模式下启动 `rewriter` 的 `RewriterServer`；主用户 Companion
的 forwarder 服务不启动 rewriter 或连接 owner resolver（主用户 owner 查询由 Companion App 的
`BridgeProvider` 懒创建 `ConnectionOwners`），启动与接线见
[architecture.md#rewriter](../architecture.md#rewriter)：

| 模式 | 客户端怎么来 | 目标怎么定 |
| --- | --- | --- |
| `CONNECT`（设备默认） | mihomo 把命中的 host 送给本地端口，客户端先发 `CONNECT` | CONNECT 的 authority |
| 透明重定向 | 内核直接改到本地端口，没有 CONNECT | 先读 ClientHello，取 SNI（明文 HTTP 用 Host） |

绑定：先绑 IPv4 loopback 临时端口，再尝试 IPv6 同端口（失败就只留 v4），`start()` 返回端口给内核。

## 11.1 证书

按 SNI 选证书：`CertEntry(hostPattern, source)` 列表，host 用 glob（大小写不敏感）匹配；没有匹配就用默认证书
（显式给的 default，否则列表第一个）。

| 来源 | 内容 |
| --- | --- |
| `CertSource.Pem(pem)` | 直接给的 PEM 字符串 |
| `CertSource.Resource("/certs/x.pem")` | classpath 资源 |

PEM 里只允许 `CERTIFICATE` 与 `PRIVATE KEY` 块：一条或多条证书组成链，**恰好一个 PKCS#8 私钥**；
加载时会用私钥对链首证书做一次签名校验，不匹配、含多余内容都直接报错。

**设备实际用的证书**：`develop/release/cert/iflytek.pem`。构建时它被编译进
`BuildConfig.DEFAULT_REWRITER_PEM`，随 APK 发布；同一文件以 `cert/iflytek.pem` 放在发布包根
（`tools/release/package.js` 负责暂存并校验）。它含私钥，是运营/构建秘密，不提交仓库、不复制进
文档目录；缺失或为空时 VPN 启动失败，报错提示在 `develop/release/cert` 放置 `iflytek.pem` 后重建。

- 通配符只匹配一级子域：`*.changyan.com` 覆盖 `api.changyan.com`、`xktptapi.changyan.com`、
  `dcp.changyan.com`，不覆盖 `a.xktptapi.changyan.com`。
- 设备启动时只注册一个 `CertEntry`，pattern 是 `*.api.changyan.com`，所以它只匹配
  `x.api.changyan.com`；`api.changyan.com`、`xktptapi.changyan.com`、`dcp.changyan.com`、
  `csmp.changyan.cn` 都落到**默认证书**（列表第一项，也就是同一张）。效果是所有被拦截的 SNI 都用
  这一张，靠的是 default fallback。
- 主机侧 rewriter 用同一个 PEM：`cert` 的源码树默认路径与打包后路径见
  [boot/README.md](../../boot/README.md#rewriter-config)；HTTPS listener 的每个 SNI 都用这张默认
  证书，客户端仍会校验主机名，SAN 不覆盖的域名不能握手。
- 设备 App 访问 boot host 的私有 listener 时用 `PinnedTls`：只信任 PEM 里的证书，空 PEM 或解析
  不出证书时 `socketFactory` 返回 `null`；`BootNetworkProbe` 因此判 `Uncertain`，
  `BootNetworkRelay.available()` 返回 `false`（判定见
  [contracts.md#boot-network-status](../contracts.md#boot-network-status)）。

设备侧与主机侧共用一个 PEM，但运行位置完全不同：设备侧在 App 进程里终止 TLS 并按规则返回，
主机侧在构建机/引导网络上做普通 HTTP(S) 代理。

## 11.2 协议与上游

- Android 9 的 `SSLParameters` 没有 ALPN setter：`applicationProtocols = ["http/1.1"]` 会抛
  `NoSuchMethodError`；接住即可——服务端不宣告 ALPN，客户端自然回退 HTTP/1.1（本来也只实现 1.1）。
- 只实现 HTTP/1.1：`CONNECT`、按 SNI/Host 定目标、`Content-Length`/chunked 的 body framing、
  keep-alive、`Expect: 100-continue`、HEAD/204/304。
- 路由命中后按动作处理（mock / 改写 / 403，见 [08](08-rules.md)）；未命中转发 origin。
- 上游走 App 进程内的 OkHttp；客户端约束（无系统代理、不跟随重定向、不重试）与 421/503 返回
  500 的处理见 [architecture.md#rewriter](../architecture.md#rewriter)。App 的
  [network_security_config.xml](../../app/src/main/res/xml/network_security_config.xml)
  在基础配置里放行 cleartext，所以明文 HTTP 转发也经过 `NetworkSecurityPolicy` 检查。
- 设备侧未命中路由的请求直接按 origin 转发；设备侧没有额外中继。
- 代理自己产生的错误：400（请求不完整/无目标）、502（上游失败或 Upgrade），正文带原因。
- 透明模式与 CONNECT 共用路由和证书；设备当前只启用 CONNECT，但服务器两种模式都实现。

## 11.3 OkHttp 证书校验

这个 `okhttp` fork 基于 OkHttp 5.5.1，`ConnectPlan.connectTls` 只做主机名校验与
`CertificatePinner` 校验，不执行证书 blocklist 检查。`CompromisedCertificateTest` 覆盖受
CVE-2026-111943 影响的中间证书链。

## 11.4 连接来源（uid → 应用）

`vpn` 的 `ConnectionOwners` 实现 `app.tekit.mihomo.ConnectionOwnerResolver`；`TekitVpnService` 在
`findProcess` 开启时把它注册给 `MihomoCore.ownerResolver`，关闭或 VPN 停止时注销并 `close()`。
mihomo 的 `PROCESS-NAME` 匹配通过 JNI 调 `MihomoCore.resolvePackage`，由该 resolver 把连接反查成
应用名。

`ConnectionOwnerResolver` 保留三参数抽象方法 `resolve(protocol, source, target)`，另有四参数
`inboundName` 重载，默认委托给三参数方法。mihomo 的 `Metadata.InName` 经 JNI 传到
Kotlin，`MihomoCore` 调四参数方法。顶层 TUN 的 inbound 名是 `DEFAULT-TUN`，第二 TUN 的 inbound
名是 `companion-tun`。`ConnectionOwners` 只在 core 模式注册；Companion 的 forwarder 服务不启动它。

`ConnectionOwners` 是 public 的，四参路由如下：

- `DEFAULT-TUN`、null 和其他名字走三参方法，解析当前用户（Managed 路径）的包；
- `companion-tun` 调 App 安装的 `CompanionOwnerBridgeRegistry.bridge`（实现是
  `DaemonCompanionOwnerBridge`）。未安装 bridge 或返回 null 都是 owner 未知，不回退到 Managed
  本用户解析。

`DaemonCompanionOwnerBridge` 通过 `DaemonClient.resolveCompanionOwner(protocol, source, target)`
同步查询 daemon：独立线程、5 s 超时；失败或超时返回 null，超时后该 App 进程后续查询快速返回
null。daemon 的 typed `resolveCompanionOwner` 只接受 primary session 且需要 companion session；
被拒绝、无 companion 或无结果都返回 null，不经过 generic dispatcher 或 exclusive gate。daemon 的
`CompanionOwnerLookup` 打开主用户（userId 0）App 的 `BridgeProvider` 并调新方法 `resolveOwner`，
由 uid 1000 在 Companion 主 App 进程里用主用户 Context 的三参 `ConnectionOwners` 解析 TCP/UDP
归属并返回 package；异常或未知返回空。该 `ConnectionOwners` 懒创建一次并常驻，close 与 provider
生命周期配对。每次查询是 daemon 线程上的一次同步 provider open/call，不是表快照。

- 10+：`ConnectivityManager.getConnectionOwnerUid(protocol, source, target)` 只返回与调用 VPN 的
  `VpnService` 隧道相关的连接（平台按 `vpn.appliesToUid(uid)` 过滤），其他返回
  `Process.INVALID_UID`。
- 9：没有这个 API，读 `/proc/net/{tcp,tcp6,udp,udp6}`。IPv4 连接可能出现在 v6 表里
  （`::ffff:a.b.c.d`），所以 IPv4 要同时查 `tcp` 与 `tcp6`。
- 匹配：本地端口相等的行里，地址完全相同优先；通配绑定（`isAnyLocalAddress`）次之——未 connect
  的 UDP 就是通配绑定。
- 表里的地址按 32 位字**小端**打印；`InetAddress.getByAddress` 会把 `::ffff:` 自动转成
  `Inet4Address`，所以直接比 `InetAddress` 即可。

forwarder 服务重建后产生新的 token，运行中的 core 用新的 fd 替换第二个 TUN（保留 top-level
TUN/rewriter/controller/secret），同 token 的重复 offer 关闭新 duplicate 而不重载。双端状态合并/UI
未实现；真机 token 替换、daemon 重连、fd 生命周期与真实设备的跨用户
provider/owner、`ConnectivityManager`/`/proc/net` 及整体路径未验证；JVM 测试不覆盖这些路径。无
Companion 时主用户没有 VPN。

```kotlin
object ProcNetSockets {
    private const val IPPROTO_TCP = 6
    private val whitespace = Regex("\\s+")

    fun ownerUid(protocol: Int, local: InetSocketAddress): Int? {
        val name = if (protocol == IPPROTO_TCP) "tcp" else "udp"
        val tables = if (local.address is Inet4Address) listOf(name, name + "6") else listOf(name + "6")
        for (table in tables) {
            val rows = runCatching { File("/proc/net/$table").readLines() }.getOrNull() ?: continue
            findUid(rows, local)?.let { return it }
        }
        return null
    }

    fun findUid(rows: List<String>, local: InetSocketAddress): Int? {
        var wildcard: Int? = null
        for (row in rows.drop(1)) {
            val columns = row.trim().split(whitespace)
            if (columns.size < 8) continue
            val (addressHex, portHex) = columns[1].split(':').takeIf { it.size == 2 } ?: continue
            if (portHex.toIntOrNull(16) != local.port) continue
            val uid = columns[7].toIntOrNull() ?: continue
            val address = decodeAddress(addressHex) ?: continue
            when {
                address == local.address -> return uid
                address.isAnyLocalAddress && wildcard == null -> wildcard = uid
            }
        }
        return wildcard
    }

    fun decodeAddress(hex: String): InetAddress? {
        if (hex.length != 8 && hex.length != 32) return null
        val bytes = ByteArray(hex.length / 2)
        for (word in 0 until hex.length / 8) {
            for (index in 0 until 4) {
                val offset = word * 8 + (3 - index) * 2
                val value = hex.substring(offset, offset + 2).toIntOrNull(16) ?: return null
                bytes[word * 4 + index] = value.toByte()
            }
        }
        return InetAddress.getByAddress(bytes)
    }
}
```

```kotlin
/** uid → 名字。整张表缓存，包变化时丢掉。 */
class ConnectionOwners(private val context: Context) : ConnectionOwnerResolver {
    private val lock = Any()
    private var names: Map<Int, String>? = null
    private var registered = false

    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = synchronized(lock) { names = null }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(packageChanges, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(packageChanges, filter)
        }
        registered = true
    }

    override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? {
        val uid = ownerUid(protocol, source, target) ?: return null
        return nameOf(uid)
    }

    fun close() {
        if (!registered) return
        registered = false
        context.unregisterReceiver(packageChanges)
    }

    private fun ownerUid(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return ProcNetSockets.ownerUid(protocol, source)
        }
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.getConnectionOwnerUid(protocol, source, target)
            .takeIf { it != Process.INVALID_UID }
    }

    private fun nameOf(uid: Int): String? {
        val table = synchronized(lock) { names ?: loadNames().also { names = it } }
        return table[uid % PER_USER_RANGE]
    }

    private fun loadNames(): Map<Int, String> = context.packageManager.getInstalledPackages(0)
        .filter { it.applicationInfo != null }
        .groupBy { it.uidOwner() }
        .map { (owner, packages) ->
            val info = packages.first()
            val name = if (packages.size == 1) info.packageName else owner
            info.applicationInfo!!.uid % PER_USER_RANGE to name
        }
        .toMap()

    private fun PackageInfo.uidOwner(): String =
        sharedUserId?.takeIf { it.isNotBlank() } ?: packageName

    private companion object {
        const val PER_USER_RANGE = 100_000
    }
}
```

该片段展示本用户三参解析与整表缓存；四参路由见上文。整表在第一次查询时建
（`getInstalledPackages(0)`），之后按 app id 命中；receiver 在 API 33+ 用
`RECEIVER_NOT_EXPORTED` 注册，更低版本用两参注册；`findProcess` 关闭或 VPN 停止时调用 `close()`
注销。

## 11.5 boot host rewriter

`boot/rewriter` 是主机侧的独立 Node.js 进程，不实现 CONNECT；HTTP/HTTPS listener 按 Host/path
匹配，私有 TLS listener 只服务 status 与 passthrough 两个路径。配置字段、监听端口、路由与
`mocks.<toggle>` 对照表、私有 API 帧和上游转发规则见
[boot/README.md](../../boot/README.md#rewriter)。

主机侧只处理普通 HTTP 请求：HTTP Upgrade（包括 WebSocket）不代理，也没有通用 relay；私有
listener 的 passthrough 只接受发往 `https://api.changyan.com` 的 GET/POST 帧
（[contracts.md#boot-network-passthrough](../contracts.md#boot-network-passthrough)）。两侧使用同一
PEM，共享固定响应、策略体与 `loginWayV3` 改写规则（[08](08-rules.md)）；设备侧在 App 进程内终止
TLS 并返回，主机侧在构建机/引导网络上做普通 HTTP(S) 代理。
