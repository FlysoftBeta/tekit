package app.tekit.daemon.core.rootd

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tekrootd side of the frozen upgrade contract (`docs/upgrade.md`). A teksystemd of one release
 * must be able to authenticate against the tekrootd of another, so that tekrootd can yield.
 */
class RootdContractTest {
    @Test
    fun `hello keeps its frozen layout`() {
        val bytes = ByteArrayOutputStream()
        RootdProtocol.writeHello(DataOutputStream(bytes), token = "ab", pid = 0x01020304, uid = 1000)
        val expected = byteArrayOf(
            0, 0, 0, 15, // frame length
            1, // HELLO
            0, RootdProtocol.VERSION.toByte(), // u16 protocol version
            0, 2, 'a'.code.toByte(), 'b'.code.toByte(), // str token
            1, 2, 3, 4, // u32 pid
            0, 0, 0x03, 0xE8.toByte(), // u32 uid
        )
        assertArrayEquals(expected, bytes.toByteArray())
    }

    @Test
    fun `kotlin and C agree on the rootd constants`() {
        val header = File("src/main/cpp/proto.h").readText()
        fun define(name: String): Int =
            Regex("""#define $name (\d+)""").find(header)?.groupValues?.get(1)?.toInt()
                ?: error("$name is not defined in proto.h")
        fun enumValue(name: String): Int =
            Regex("""\b$name = (\d+),""").find(header)?.groupValues?.get(1)?.toInt()
                ?: error("$name is not in a proto.h enum")

        assertEquals(RootdProtocol.VERSION, define("TK_PROTOCOL_VERSION"))
        assertEquals(RootdProtocol.HELLO, enumValue("TK_FRAME_HELLO"))
        assertEquals(RootdProtocol.ERROR, enumValue("TK_FRAME_ERROR"))
        assertEquals(RootdProtocol.OP_SHUTDOWN, enumValue("TK_OP_SHUTDOWN"))
        assertEquals(RootdProtocol.FILE_EXCHANGE, enumValue("TK_FILE_EXCHANGE"))
        assertEquals(1, enumValue("TK_ERR_UNAVAILABLE"))
        assertEquals(RootdProtocol.HELPER_FILED, enumValue("TK_ROLE_FILED"))
        assertEquals(RootdProtocol.HELPER_STORE, enumValue("TK_ROLE_MDMSTORE"))
        assertEquals(RootdProtocol.HELPER_SERVICE, enumValue("TK_ROLE_MDMSERVICE"))
        assertEquals(3, enumValue("TK_ROLE_COUNT"))
    }

    @Test
    fun `the reply timeout covers the longest request tekrootd may take`() {
        val header = File("src/main/cpp/proto.h").readText()
        fun define(name: String): Long =
            Regex("""#define $name (\d+)""").find(header)?.groupValues?.get(1)?.toLong()
                ?: error("$name is not defined in proto.h")

        val longest = define("TK_OPEN_HELPER_TIMEOUT_MS") + define("TK_HELPER_TIMEOUT_MS")
        assertTrue(RootdProtocol.REPLY_TIMEOUT_MS > longest)
    }

    @Test
    fun `the no-controller exit time matches proto h`() {
        val header = File("src/main/cpp/proto.h").readText()
        val value = Regex("""#define TK_NO_CONTROLLER_EXIT_MS (\d+)""").find(header)?.groupValues?.get(1)?.toLong()
            ?: error("TK_NO_CONTROLLER_EXIT_MS is not defined in proto.h")
        assertEquals(RootdProtocol.NO_CONTROLLER_EXIT_MS, value)
    }
}
