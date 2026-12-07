package app.tekit.vpn

import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Finds a socket's owner uid in the kernel's `/proc/net` tables. Android 10 closes these tables to
 * apps, so only Android 9 uses this; later releases ask ConnectivityManager instead.
 */
internal object ProcNetSockets {
    private const val IPPROTO_TCP = 6

    /** The uid of the socket bound to [local], or null when no table row matches. */
    fun ownerUid(protocol: Int, local: InetSocketAddress): Int? {
        val name = if (protocol == IPPROTO_TCP) "tcp" else "udp"
        val address = local.address
        // An IPv4 connection from a dual-stack socket is listed in the v6 table as ::ffff:a.b.c.d.
        val tables = if (address is Inet4Address) listOf(name, name + "6") else listOf(name + "6")
        for (table in tables) {
            val rows = try {
                File("/proc/net/$table").readLines()
            } catch (failure: IOException) {
                continue
            }
            findUid(rows, local)?.let { return it }
        }
        return null
    }

    /**
     * Picks the row whose local port matches [local]; an exact address wins over a wildcard bind,
     * which unconnected UDP sockets use.
     */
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

    /**
     * The tables print each 32-bit word of the address in host (little-endian) byte order.
     * [InetAddress.getByAddress] turns an IPv4-mapped v6 address into its [Inet4Address].
     */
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

    private val WHITESPACE = Regex("\\s+")
}
