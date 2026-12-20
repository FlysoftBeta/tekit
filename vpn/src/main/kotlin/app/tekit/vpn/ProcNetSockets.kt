package app.tekit.vpn

import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Finds a socket's owner uid in the kernel's `/proc/net` tables. Android 10 closes these tables to
 * apps, so only Android 9 uses this; later releases ask ConnectivityManager instead.
 */
internal object ProcNetSockets {
    private const val IPPROTO_TCP = 6
    private const val WILDCARD_MATCH = 1
    private const val EXACT_MATCH = 2
    private val whitespace = Regex("\\s+")

    /** The uid of the best match for [local], or null if it is missing or ambiguous. */
    fun ownerUid(protocol: Int, local: InetSocketAddress): Int? {
        val name = if (protocol == IPPROTO_TCP) "tcp" else "udp"
        // An IPv4 connection on a dual-stack socket is listed in the v6 table as ::ffff:a.b.c.d.
        val tables = if (local.address is Inet4Address) listOf(name, name + "6") else listOf(name + "6")
        val rows = tables.mapNotNull { table ->
            runCatching { File("/proc/net/$table").readLines() }.getOrNull()
        }
        return findUid(rows, local)
    }

    /**
     * An exact address wins over a wildcard bind, which unconnected UDP sockets use. The best
     * matches across the applicable tables must agree on one uid.
     */
    fun findUid(tables: List<List<String>>, local: InetSocketAddress): Int? {
        var bestRank = 0
        var bestUid: Int? = null
        for (row in tables.asSequence().flatMap { it.asSequence().drop(1) }) {
            val columns = row.trim().split(whitespace)
            if (columns.size < 8) continue
            val (addressHex, portHex) = columns[1].split(':').takeIf { it.size == 2 } ?: continue
            if (portHex.toIntOrNull(16) != local.port) continue
            val uid = columns[7].toIntOrNull() ?: continue
            val address = decodeAddress(addressHex) ?: continue
            val rank = when {
                address == local.address -> EXACT_MATCH
                address.isAnyLocalAddress -> WILDCARD_MATCH
                else -> continue
            }
            if (rank > bestRank) {
                bestRank = rank
                bestUid = uid
            } else if (rank == bestRank && uid != bestUid) {
                bestUid = null
            }
        }
        return bestUid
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
}
