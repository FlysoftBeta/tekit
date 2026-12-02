package app.tekit.protocol

import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FrameCodecTest {
    @Test
    fun roundTripsEveryFrameSubtype() {
        val frames = listOf(
            Frame.Response(4_294_967_296L, JsonNull),
            Frame.Failure(12, RpcError(ErrorCode.NOT_FOUND, "missing")),
        )
        frames.forEach { frame -> assertEquals(frame, FrameCodec.decode(FrameCodec.encode(frame))) }
    }

    @Test
    fun rejectsUnknownField() {
        assertMalformed("""{"type":"response","id":1,"result":null,"extra":true}""")
    }

    @Test
    fun rejectsMissingField() {
        assertMalformed("""{"type":"failure","id":1}""")
    }

    @Test
    fun rejectsUnknownType() {
        assertMalformed("""{"type":"unknown"}""")
    }

    private fun assertMalformed(json: String) {
        val failure = assertThrows(RpcException::class.java) { FrameCodec.decode(json) }
        assertEquals(ErrorCode.PROTOCOL, failure.code)
    }
}
