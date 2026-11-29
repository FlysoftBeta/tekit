package app.tekit.daemon.core

import app.tekit.daemon.helper.HelperWire
import app.tekit.protocol.LauncherAppRow
import app.tekit.protocol.LauncherEnsureResult
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The launcher helper wire is internal to one release, but its layout must match the C helper's
 * parser exactly; these tests pin the bytes on both sides of the new ops.
 */
class LauncherWireTest {
    @Test
    fun `ensure body is the user id followed by package and app name pairs`() {
        val body = HelperWire.launcherEnsureBody(
            "1001",
            listOf(
                LauncherAppRow(packageName = "com.example.a", appName = "Example A"),
                LauncherAppRow(packageName = "com.example.b", appName = "Example B"),
            ),
        )
        val input = DataInputStream(ByteArrayInputStream(body))
        assertEquals("1001", readString(input))
        assertEquals(2, input.readInt())
        assertEquals("com.example.a", readString(input))
        assertEquals("Example A", readString(input))
        assertEquals("com.example.b", readString(input))
        assertEquals("Example B", readString(input))
        assertEquals(-1, input.read())
    }

    @Test
    fun `ensure reply is inserted then updated`() {
        val body = byteArrayOf(0, 0, 0, 2, 0, 0, 0, 5)
        val input = DataInputStream(ByteArrayInputStream(body))
        assertEquals(2, input.readInt())
        assertEquals(5, input.readInt())
        assertEquals(
            LauncherEnsureResult(inserted = 2, updated = 5),
            HelperWire.parseLauncherEnsureReply(body),
        )
        val frame = HelperWire.decodeReply(replyFrame(id = 7, body = body))
        assertEquals(7, frame.id)
        assertEquals(
            LauncherEnsureResult(inserted = 2, updated = 5),
            HelperWire.parseLauncherEnsureReply(frame.body),
        )
    }

    @Test
    fun `remove request is the package name and the reply is one count`() {
        val body = HelperWire.launcherRemoveBody("com.example.a")
        val input = DataInputStream(ByteArrayInputStream(body))
        assertEquals("com.example.a", readString(input))
        assertEquals(-1, input.read())
        val reply = byteArrayOf(0, 0, 0, 7)
        assertEquals(7, DataInputStream(ByteArrayInputStream(reply)).readInt())
        assertEquals(7, HelperWire.parseLauncherRemoveReply(reply))
        val frame = HelperWire.decodeReply(replyFrame(id = 9, body = reply))
        assertEquals(9, frame.id)
        assertEquals(7, HelperWire.parseLauncherRemoveReply(frame.body))
    }

    @Test
    fun `too many rows are rejected`() {
        val apps = List(HelperWire.MAX_LAUNCHER_ROWS + 1) { index ->
            LauncherAppRow(packageName = "com.example.$index", appName = "App $index")
        }
        assertThrows(RpcException::class.java) { HelperWire.launcherEnsureBody("1001", apps) }
    }

    @Test
    fun `a truncated reply is rejected`() {
        assertThrows(EOFException::class.java) {
            HelperWire.parseLauncherEnsureReply(byteArrayOf(0, 0, 0))
        }
        assertThrows(EOFException::class.java) {
            HelperWire.parseLauncherRemoveReply(byteArrayOf(0, 0))
        }
    }

    @Test
    fun `a reply with trailing bytes is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            HelperWire.parseLauncherEnsureReply(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 2, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HelperWire.parseLauncherRemoveReply(byteArrayOf(0, 0, 0, 1, 0))
        }
    }

    private fun replyFrame(id: Int, body: ByteArray): ByteArray {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { output ->
            output.writeByte(HelperWire.TYPE_REPLY)
            output.writeInt(id)
            output.write(body)
        }
        val frame = payload.toByteArray()
        return ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeInt(frame.size)
                output.write(frame)
            }
        }.toByteArray()
    }

    private fun readString(input: DataInputStream): String {
        val bytes = ByteArray(input.readUnsignedShort())
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }
}
