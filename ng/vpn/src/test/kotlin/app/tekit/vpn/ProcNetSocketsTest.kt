package app.tekit.vpn

import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcNetSocketsTest {
    private val header =
        "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"

    @Test
    fun decodesLittleEndianWords() {
        assertEquals(InetAddress.getByName("172.19.0.1"), ProcNetSockets.decodeAddress("010013AC"))
        assertEquals(
            InetAddress.getByName("172.19.0.1"),
            ProcNetSockets.decodeAddress("0000000000000000FFFF0000010013AC"),
        )
        assertEquals(
            InetAddress.getByName("fdfe:dcba:9876::1"),
            ProcNetSockets.decodeAddress("BADCFEFD00007698000000000100" + "0000"),
        )
    }

    @Test
    fun matchesTheLocalAddressAndPort() {
        val rows = listOf(
            header,
            "   0: 010013AC:9C40 0E0C0C0C:01BB 02 00000000:00000000 00:00000000 00000000 10061        0 1 1 0",
            "   1: 010013AC:9C41 0E0C0C0C:01BB 02 00000000:00000000 00:00000000 00000000 10062        0 2 1 0",
        )
        assertEquals(10062, ProcNetSockets.findUid(rows, InetSocketAddress("172.19.0.1", 0x9C41)))
        assertNull(ProcNetSockets.findUid(rows, InetSocketAddress("172.19.0.1", 0x9C42)))
    }

    @Test
    fun matchesMappedAndWildcardRows() {
        val rows = listOf(
            header,
            "   0: 00000000000000000000000000000000:A000 00000000000000000000000000000000:0000 07 " +
                "00000000:00000000 00:00000000 00000000 10070        0 3 2 0",
            "   1: 0000000000000000FFFF0000010013AC:A001 0000000000000000FFFF00000E0C0C0C:01BB 01 " +
                "00000000:00000000 00:00000000 00000000 10071        0 4 1 0",
        )
        assertEquals(10071, ProcNetSockets.findUid(rows, InetSocketAddress("172.19.0.1", 0xA001)))
        assertEquals(10070, ProcNetSockets.findUid(rows, InetSocketAddress("172.19.0.1", 0xA000)))
    }

    @Test
    fun anExactAddressWinsOverAnEarlierWildcard() {
        val rows = listOf(
            header,
            "   0: 00000000000000000000000000000000:A000 00000000000000000000000000000000:0000 07 " +
                "00000000:00000000 00:00000000 00000000 10070        0 3 2 0",
            "   1: 010013AC:A000 0E0C0C0C:01BB 01 00000000:00000000 00:00000000 00000000 10071        0 4 1 0",
        )
        assertEquals(10071, ProcNetSockets.findUid(rows, InetSocketAddress("172.19.0.1", 0xA000)))
    }

    @Test
    fun ignoresMalformedRows() {
        val rows = listOf(
            header,
            "   0: 010013AC 0E0C0C0C:01BB 01 00000000:00000000 00:00000000 00000000 10070 0 1",
            "   1: 010013AC:A001 0E0C0C0C:01BB 01 00000000:00000000 00:00000000 00000000 nope 0 1",
            "   2: ZZZZ:A001 0E0C0C0C:01BB 01 00000000:00000000 00:00000000 00000000 10072 0 1",
        )
        assertNull(ProcNetSockets.findUid(rows, InetSocketAddress("172.19.0.1", 0xA001)))
    }
}
