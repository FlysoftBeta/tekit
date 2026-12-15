# 11. Rewriter 服务器与证书

本地 rewriter 是“代理 + 终止 TLS + 按路由返回/改写”的一体件。设备侧入口是 `rewriter` 的
`RewriterServer`，由 App 的 `TekitVpnService` 在 CONNECT 模式下启动：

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
`BuildConfig.DEFAULT_REWRITER_PEM`，随 APK 发布；同一个文件也以 `cert/iflytek.pem` 放在发布包根
（`tools/release/package.js` 负责暂存并校验）。它含私钥，是运营/构建秘密，不提交仓库、不复制进
文档目录；缺失或为空时 VPN 启动直接失败，报错会指向这个路径。

- 通配符只匹配一级子域：`*.changyan.com` 覆盖 `api.changyan.com`、`xktptapi.changyan.com`、
  `dcp.changyan.com`，不覆盖 `a.xktptapi.changyan.com`。
- 设备注册的是 `CertEntry("*." + "api.changyan.com", cert)`，这个 pattern 只匹配
  `x.api.changyan.com`；真实 host 全部落到**默认证书**，也就是同一张。效果是“所有被拦截的 SNI
  都用这一张”，原因是 default fallback，不是 pattern 命中。
- 主机侧 rewriter 用同一个 PEM：config 的 `cert` 在源码树默认
  `../../develop/release/cert/iflytek.pem`，打包后为 `../../cert/iflytek.pem`；HTTPS listener 的
  每个 SNI 都用这张默认证书；客户端仍会校验主机名，SAN 不覆盖的域名不能握手。

## 11.2 协议与上游

- Android 9 的 `SSLParameters` 没有 ALPN setter：`applicationProtocols = ["http/1.1"]` 会抛
  `NoSuchMethodError`；接住即可——服务端不宣告 ALPN，客户端自然回退 HTTP/1.1（本来也只实现 1.1）。
- 只实现 HTTP/1.1：`CONNECT`、按 SNI/Host 定目标、`Content-Length`/chunked 的 body framing、
  keep-alive、`Expect: 100-continue`、HEAD/204/304。
- 路由命中后按动作处理（mock / 改写 / 403，见 [08](08-rules.md)）；未命中转发 origin。
- 上游用自己的 OkHttp：`proxy(NO_PROXY)`、不跟随重定向、`retryOnConnectionFailure(false)`。
- App 的 [network_security_config.xml](../../app/src/main/res/xml/network_security_config.xml)
  在基础配置里放行 cleartext。上游 OkHttp 在 App 进程内运行，明文 HTTP 转发同样经过
  `NetworkSecurityPolicy` 检查。
- OkHttp 即使关了重试也可能重放 421/503，所以在 network interceptor 里把这两种状态改成 500 再返回。
- 设备侧没有额外中继：未命中路由的请求直接按 origin 转发，不存在“探测到中继后失败必须 502”的
  分支，也没有 relay。
- 代理自己产生的错误：400（请求不完整/无目标）、502（上游失败或 Upgrade），正文带原因。
- 透明模式与 CONNECT 共用路由和证书；设备当前只启用 CONNECT，但服务器两种模式都实现。

## 11.3 OkHttp 去掉了证书 blocklist

上游 OkHttp 5.5.1 在 `ConnectPlan.connectTls` 里用 `CertificateBlocklist` 拒绝 8 张受
CVE-2026-111943 影响的证书。这个 fork（`okhttp`）删掉了
`okhttp3/internal/tls/CertificateBlocklist.kt` 和那处检查，`connectTls` 只保留主机名校验 +
`CertificatePinner` 校验——否则 OEM 侧那几张证书会直接连不上。

## 11.4 连接来源（uid → 应用）

给 mihomo 的 `PROCESS-NAME` 规则用：一条连接反查是哪个应用发的。`vpn` 的 `ConnectionOwners`
实现 `ConnectionOwnerResolver`，rewriter 只拿到 `uid -> name`。

- 10+：`ConnectivityManager.getConnectionOwnerUid(protocol, source, target)`；只回答当前 VPN 应用
  自己的连接，其他返回 `Process.INVALID_UID`。
- 9：没有这个 API，读 `/proc/net/{tcp,tcp6,udp,udp6}`。IPv4 连接可能出现在 v6 表里
  （`::ffff:a.b.c.d`），所以 IPv4 要同时查 `tcp` 与 `tcp6`。
- 匹配：本地端口相等的行里，地址完全相同优先；通配绑定（`isAnyLocalAddress`）次之——未 connect
  的 UDP 就是通配绑定。
- 表里的地址按 32 位字**小端**打印；`InetAddress.getByAddress` 会把 `::ffff:` 自动转成
  `Inet4Address`，所以直接比 `InetAddress` 即可。

```kotlin
object ProcNetSockets {
    private const val IPPROTO_TCP = 6
    private val WHITESPACE = Regex("\\s+")

    fun ownerUid(protocol: Int, local: InetSocketAddress): Int? {
        val name = if (protocol == IPPROTO_TCP) "tcp" else "udp"
        val tables = if (local.address is Inet4Address) listOf(name, "${name}6") else listOf("${name}6")
        for (table in tables) {
            val rows = runCatching { File("/proc/net/$table").readLines() }.getOrNull() ?: continue
            findUid(rows, local)?.let { return it }
        }
        return null
    }

    fun findUid(rows: List<String>, local: InetSocketAddress): Int? {
        var wildcard: Int? = null
        for (row in rows.drop(1)) {
            val columns = row.trim().split(WHITESPACE)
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
    }

    override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? =
        ownerUid(protocol, source, target)?.let(::nameOf)

    fun close() = context.unregisterReceiver(packageChanges)

    private fun ownerUid(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ProcNetSockets.ownerUid(protocol, source)
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.getConnectionOwnerUid(protocol, source, target)
            .takeIf { it != Process.INVALID_UID }
    }

    private fun nameOf(uid: Int): String? =
        synchronized(lock) { names ?: loadNames().also { names = it } }[uid % PER_USER_RANGE]

    /** 按 app id 建表：同一个包在每个用户下名字一致。 */
    private fun loadNames(): Map<Int, String> = context.packageManager.getInstalledPackages(0)
        .filter { it.applicationInfo != null }
        .groupBy { it.sharedUserId?.takeIf { id -> id.isNotBlank() } ?: it.packageName }
        .map { (shared, packages) ->
            val info = packages.first()
            val name = if (packages.size == 1) info.packageName else shared
            info.applicationInfo!!.uid % PER_USER_RANGE to name
        }
        .toMap()

    private companion object {
        const val PER_USER_RANGE = 100_000
    }
}
```

整表只在第一次查询时建（`getInstalledPackages(0)` 几十毫秒），之后按 app id 命中；
receiver 用 `RECEIVER_NOT_EXPORTED`（API 33+）或旧式注册，VPN 停止时调 `close()` 注销。

## 11.5 boot host rewriter

`boot/rewriter` 是**主机侧**的独立 Node.js 进程，不是设备 VPN 的一部分，也不做 CONNECT：

- 监听 `listen.httpPort`（默认 80）、`listen.httpsPort`（默认 443）和 `listen.privatePort`
  （默认 44752；`null` 关闭），至少开一个；`0` 绑临时端口；
- `cert` 指向 combined PEM，源码树默认 `../../develop/release/cert/iflytek.pem`，打包后为
  `../../cert/iflytek.pem`；HTTPS 和 private listener 用同一张证书；
- 路由是 [08](08-rules.md) 的主机侧集合：固定 MDM 成功 JSON、403、登录方式响应改写、五个策略/site
  body、`dcp-upload/upload` 与 `admin/v3/log/upload` 成功体；`mocks.<name>` 为 `false` 时该路由不命中；
- 未命中路由且 `upstream: true` 时按 origin 转发（HTTPS listener 走 HTTPS，HTTP listener 走 HTTP），
  去掉 hop-by-hop header，30 秒超时或 origin 错误返回 502；`upstream: false` 时返回 404；改写路由
  对响应做 4 MiB 有界缓冲后改写，超过上限按原响应流式返回；
- private listener 只回答 `GET /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status`，返回
  `{"network":"tekit","role":"boot","version":1}`；同路径其它方法 405，其它路径 404，不查 mocks、
  不走上游。设备 App 固定同一张证书读取它来判断是否到达 boot network；
- 没有 WebSocket passthrough、没有 relay；私有 listener 有一个显式的 HTTP passthrough，只用于 App 的 V7 请求，公共 listener 的 `queryApplication` 路由仍然 403；
- 五个策略体编译进 `boot/rewriter/mock.data.js`，改 `mock/` 后运行
  `node boot/scripts/build-mocks.js`；发布工具会自动跑这一步。

设备侧与主机侧共用一个 PEM，但运行位置完全不同：设备侧在 App 进程里终止 TLS 并按规则返回，
主机侧在构建机/引导网络上做普通 HTTP(S) 代理。
