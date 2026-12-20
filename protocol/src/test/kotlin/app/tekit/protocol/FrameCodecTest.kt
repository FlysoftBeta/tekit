package app.tekit.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameCodecTest {
    @Test
    fun responseRoundTrip() {
        val frame = Frame.Response(42, JsonObject(mapOf("daemonVersion" to JsonPrimitive("3.0.0"))))

        assertEquals(frame, FrameCodec.decode(FrameCodec.encode(frame)))
    }

    @Test
    fun failureRoundTrip() {
        val frame = Frame.Failure(7, RpcError(ErrorCode.IO_ERROR, "disk full"))

        assertEquals(frame, FrameCodec.decode(FrameCodec.encode(frame)))
    }

    @Test
    fun frameCarriesTypeDiscriminator() {
        val text = FrameCodec.encode(Frame.Failure(1, RpcError(ErrorCode.PROTOCOL, "bad")))

        assertTrue(text, text.contains("\"type\":\"failure\""))
    }

    @Test
    fun unknownFrameFieldIsRejected() {
        assertProtocolFailure("""{"type":"response","id":1,"result":{},"detail":"extra"}""")
    }

    @Test
    fun unknownErrorFieldIsRejected() {
        assertProtocolFailure(
            """{"type":"failure","id":1,"error":{"code":"internal","message":"x","detail":"extra"}}""",
        )
    }

    @Test
    fun malformedFrameIsRejected() {
        assertProtocolFailure("{")
        assertProtocolFailure("""{"type":"response","id":1}""")
        assertProtocolFailure("""{"type":"other","id":1}""")
        assertProtocolFailure("""{"type":"response","id":1,"result":{}} trailing""")
    }

    private fun assertProtocolFailure(text: String) {
        val failure = assertThrows(RpcException::class.java) { FrameCodec.decode(text) }

        assertEquals(text, ErrorCode.PROTOCOL, failure.code)
    }
}
