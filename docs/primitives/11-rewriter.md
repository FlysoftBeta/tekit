# 11. Rewriter 与连接归属

设备侧本地 rewriter 是代理 + 终止 TLS 的进程；主机侧是独立 Node.js 进程。这里只记平台、协议与
第三方库约束。

## 11.1 协议与 TLS 平台限制

- Android 9 的 `SSLParameters` 没有 ALPN setter：`applicationProtocols = ["http/1.1"]` 会抛
  `NoSuchMethodError`；接住即可——服务端不宣告 ALPN，客户端自然回退 HTTP/1.1。
- 只实现 HTTP/1.1：`CONNECT`、按 SNI/Host 定目标、`Content-Length`/chunked 的 body framing、
  keep-alive、`Expect: 100-continue`、HEAD/204/304。
- 明文 HTTP 转发受 `NetworkSecurityPolicy` 检查；应用的 `network_security_config` 放行 cleartext 时
  才能转发明文。

## 11.2 OkHttp 证书校验

这个 okhttp fork 的 `ConnectPlan.connectTls` 只做主机名校验与 `CertificatePinner` 校验，不执行证书
blocklist 检查（包括受 CVE-2026-111943 影响的中间证书链）。

## 11.3 连接来源（uid → 应用）

`ConnectivityManager.getConnectionOwnerUid(protocol, local, remote)`（Android 10 / API 29 起）：

- 调用者必须是当前活跃的 `VpnService` owner，或持有 `NETWORK_STACK` 权限的系统组件；否则抛
  `SecurityException`（`"App must either be an active VPN or have the NETWORK_STACK permission"`），
  不是返回空结果。
- 返回的 uid 还会按该调用 VPN 的 `appliesToUid(uid)` 过滤：不属于该 VPN 范围的连接返回
  `Process.INVALID_UID`；协议只接受 TCP/UDP。
- 因此，查询某个用户 TUN 的连接必须在拥有该 TUN 的 `VpnService` 所在进程/UID 中执行：不拥有它的
  uid 1000 进程或另一个用户的 `VpnService` 都不能查询它；另一个用户里拥有自己 VPN 的 core 虽能通过
  owner 检查，但其他用户的连接不在它的 `appliesToUid` 范围内，同样得到 `Process.INVALID_UID`。
- Android 9 没有这个 API，只能读 `/proc/net`。

Android 9 的 `/proc/net` 路径：

- 读 `/proc/net/{tcp,tcp6,udp,udp6}`。IPv4 连接可能出现在 v6 表里（`::ffff:a.b.c.d`），所以 IPv4
  要同时查 `tcp` 与 `tcp6`。
- 匹配：本地端口相等的行里，地址完全相同优先；通配绑定（`isAnyLocalAddress`）次之——未 connect
  的 UDP 就是通配绑定。
- 表里的地址按 32 位字**小端**打印；`InetAddress.getByAddress` 会把 `::ffff:` 自动转成
  `Inet4Address`，所以直接比 `InetAddress` 即可。
- `/proc/net` 是按网络命名空间可见的；按本地端口和地址匹配无法区分不同用户里的同名端口，跨用户/
  端口冲突与设备上的可见性需要在真机上确认。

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

uid → 应用名可用 `PackageManager.getInstalledPackages(0)` 按 `uid % 100000` 建表；`sharedUserId`
会让多个包共用一个 uid，包增删后要丢掉缓存。`ConnectivityManager` 与 `/proc/net` 两条路径、以及
跨用户的 owner 查询在真机上未验证；JVM 测试不覆盖这些路径。

## 11.4 主机侧 HTTP(S) listener

主机侧 rewriter 是独立 Node.js 进程，不实现 CONNECT；HTTP/HTTPS listener 按 Host/path 匹配。
它只处理普通 HTTP 请求：HTTP Upgrade（包括 WebSocket）不代理，也没有通用 relay。配置与协议细节
见 [boot/README.md](../../boot/README.md)。
