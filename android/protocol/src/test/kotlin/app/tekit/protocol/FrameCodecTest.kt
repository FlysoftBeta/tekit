package app.tekit.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class FrameCodecTest {
    @Test
    fun roundTripsEveryFrameSubtype() {
        val frames = listOf(
            Frame.Hello(Role.SYSTEMD, Endpoints.PROTOCOL_VERSION, 42, 2000, null),
            Frame.HelloAck(Role.ROOTD, 43, 2000),
            Frame.Request(4_294_967_296L, "test.echo", buildJsonObject { put("text", "caf\u00e9") }),
            Frame.Response(4_294_967_296L, JsonNull),
            Frame.Failure(12, RpcError(ErrorCode.NOT_FOUND, "missing")),
            Frame.Event("test.changed", JsonPrimitive(true)),
        )
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output -> frames.forEach { FrameCodec.write(output, it) } }

        DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { input ->
            frames.forEach { frame -> assertEquals(frame, FrameCodec.read(input)) }
            assertNull(FrameCodec.read(input))
        }
    }

    @Test
    fun rejectsUnknownField() {
        assertMalformed("""{"type":"event","name":"test.changed","payload":null,"extra":true}""")
    }

    @Test
    fun rejectsMissingNullableField() {
        assertMalformed("""{"type":"hello","role":"systemd","protocolVersion":1,"pid":42,"uid":2000}""")
    }

    @Test
    fun rejectsUnknownType() {
        assertMalformed("""{"type":"unknown"}""")
    }

    @Test
    fun rejectsOversizedLengthBeforeReadingPayload() {
        val bytes = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(FrameCodec.MAX_FRAME_BYTES + 1).array()
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val failure = assertThrows(RpcException::class.java) { FrameCodec.read(input) }
            assertEquals(ErrorCode.PROTOCOL, failure.code)
        }
    }

    @Test
    fun returnsNullAtCleanEof() {
        DataInputStream(ByteArrayInputStream(byteArrayOf())).use { input ->
            assertNull(FrameCodec.read(input))
        }
    }

    @Test
    fun partialLengthIsNotCleanEof() {
        DataInputStream(ByteArrayInputStream(byteArrayOf(0, 0, 0))).use { input ->
            assertThrows(EOFException::class.java) { FrameCodec.read(input) }
        }
    }

    private fun assertMalformed(json: String) {
        val failure = assertThrows(RpcException::class.java) { FrameCodec.decode(json) }
        assertEquals(ErrorCode.PROTOCOL, failure.code)
    }
}
