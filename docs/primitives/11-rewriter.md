# 11. Rewriter 与连接归属

设备侧 rewriter 处理代理连接及其 TLS 会话。主机侧 Node.js listener 接收 HTTP(S) 请求。查询连接所属应用时，socket 归属与包名分别解析。

## 11.1 协议与 TLS 平台限制

| 接口或协议 | 边界 |
| --- | --- |
| TLS ALPN | 支持 setter 时用 `SSLParameters.applicationProtocols` 声明 `http/1.1`。Android 9 的 setter 调用会抛 `NoSuchMethodError`，保留无 ALPN 协商的 HTTP/1.1 会话。 |
| HTTP/1.1 | 接受 `CONNECT`，并使用 SNI 或 Host 确定目标。支持 `Content-Length`、chunked、keep-alive 与 `Expect: 100-continue`，以及 HEAD、204、304 的无响应体语义。 |
| 明文 HTTP | 受 `NetworkSecurityPolicy` 约束。需要应用的 `network_security_config` 允许 cleartext。 |

## 11.2 OkHttp 证书校验

OkHttp fork 的 `ConnectPlan.connectTls` 对连接执行主机名校验和 `CertificatePinner` 校验。该方法的检查范围不包含证书 blocklist，包括中间证书的 blocklist 检查。

## 11.3 连接来源（uid → 应用）

Android 10（API 29）起，可传入协议号、本地地址和远端地址调用
`ConnectivityManager.getConnectionOwnerUid(protocol, local, remote)`。协议限于 TCP 或 UDP。

| 条件 | 结果 |
| --- | --- |
| 调用者拥有当前活跃的 `VpnService`，或是持有 `NETWORK_STACK` 的系统组件 | 允许进入查询 |
| 调用者没有 VPN owner 身份与 `NETWORK_STACK` 权限 | 抛出 `SecurityException("App must either be an active VPN or have the NETWORK_STACK permission")` |
| 连接 UID 在调用者 VPN 的 `appliesToUid(uid)` 范围外 | 返回 `Process.INVALID_UID` |

查询指定用户 TUN 的 VPN 调用由持有该 TUN 的 `VpnService` UID 发起。UID 1000 本身不会取得 owner 身份。另一用户的活跃 VPN 只能查询其 `appliesToUid` 覆盖的连接。

Android 9 的连接归属来自 `/proc/net/{tcp,tcp6,udp,udp6}`，可见范围取决于网络命名空间。
IPv4 同时检查对应的 IPv4 和 IPv6 表，因为 IPv4 地址可能作为 `::ffff:a.b.c.d` 出现在 IPv6 表中。
每个 32 位字按小端表示，`InetAddress.getByAddress` 可将 IPv4 映射地址还原为 `Inet4Address`。

下例按表查找并取首个匹配结果。在同一张表的同端口行中，优先匹配本地地址，再接受通配地址。未 connect 的 UDP socket 可使用通配绑定。
只按本地地址与端口匹配时，跨用户的同地址同端口 socket 无法区分。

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

应用名可以用 `PackageManager.getInstalledPackages(0)` 建表，以 `uid % 100000` 取 appId。
使用 `sharedUserId` 的多个包可共用一个 UID。软件包增删时丢弃缓存。

## 11.4 主机侧 HTTP(S) listener

主机侧 HTTP 和 HTTPS listener 按 Host 与 path 匹配普通 HTTP 请求。协议范围排除 CONNECT、HTTP Upgrade（含 WebSocket）和通用转发。配置见 [主机侧 rewriter](../../boot/README.md)。
