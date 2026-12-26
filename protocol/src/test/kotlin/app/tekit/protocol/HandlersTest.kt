package app.tekit.protocol

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HandlersTest {
    private val noUnexpected: (String, Throwable) -> Unit = { method, failure ->
        throw AssertionError("unexpected failure in $method", failure)
    }

    @Test
    fun dispatchReturnsTheHandlerResult() = runBlocking {
        val hello = HelloResult(Endpoints.PROTOCOL_VERSION, 55, 1234, Endpoints.SYSTEM_UID, DaemonState.SERVING)
        val handlers = Handlers(noUnexpected)
        handlers.on(Methods.SystemHello) { hello }

        val response = handlers.dispatch(3, "system.hello", JsonObject(emptyMap())) as Frame.Response

        assertEquals(3L, response.id)
        assertEquals(hello, Methods.SystemHello.decodeResult(response.result))
    }

    @Test
    fun rpcExceptionKeepsItsCode() = runBlocking {
        var reported: Pair<String, RpcException>? = null
        val handlers = Handlers(noUnexpected) { method, failure -> reported = method to failure }
        val cause = SecurityException("not allowed")
        val denied = RpcException(ErrorCode.PERMISSION_DENIED, "not allowed", cause)
        handlers.on(Methods.SystemPolicy) { throw denied }
        val params = encodeJson(
            Methods.SystemPolicy.params,
            DevicePolicy(false, false, false, true, emptyList()),
        )

        val failure = handlers.dispatch(4, "system.policy", params) as Frame.Failure

        assertEquals(4L, failure.id)
        assertEquals(ErrorCode.PERMISSION_DENIED, failure.error.code)
        assertEquals("not allowed", failure.error.message)
        assertEquals("system.policy", reported?.first)
        assertSame(denied, reported?.second)
    }

    @Test
    fun unexpectedFailureBecomesInternalAndIsReported() = runBlocking {
        var reported: Pair<String, Throwable>? = null
        val handlers = Handlers(onUnexpected = { method, failure -> reported = method to failure })
        val boom = IllegalStateException("boom")
        handlers.on(Methods.SystemHello) { throw boom }

        val failure = handlers.dispatch(5, "system.hello", JsonObject(emptyMap())) as Frame.Failure
        val actual = reported

        assertEquals(ErrorCode.INTERNAL, failure.error.code)
        assertTrue(failure.error.message, failure.error.message.contains("boom"))
        assertEquals("system.hello", actual?.first)
        assertSame(boom, actual?.second)
    }

    @Test
    fun cancellationEscapesWithoutReportingAFailure() = runBlocking {
        val handlers = Handlers(noUnexpected) { _, failure ->
            throw AssertionError("unexpected RPC failure", failure)
        }
        val cancelled = CancellationException("cancelled")
        handlers.on(Methods.SystemHello) { throw cancelled }

        try {
            handlers.dispatch(8, "system.hello", JsonObject(emptyMap()))
            throw AssertionError("expected dispatch to be cancelled")
        } catch (failure: CancellationException) {
            assertSame(cancelled, failure)
        }
    }

    @Test
    fun unknownMethodIsRejected() = runBlocking {
        val handlers = Handlers(noUnexpected)

        val failure = handlers.dispatch(6, "system.unknown", JsonObject(emptyMap())) as Frame.Failure

        assertEquals(ErrorCode.UNKNOWN_METHOD, failure.error.code)
    }

    @Test
    fun malformedParamsBecomeBadRequest() = runBlocking {
        val handlers = Handlers(noUnexpected)
        handlers.on(Methods.SystemPolicy) { }

        val failure = handlers.dispatch(7, "system.policy", JsonObject(emptyMap())) as Frame.Failure

        assertEquals(ErrorCode.BAD_REQUEST, failure.error.code)
    }

    @Test
    fun decodeParamsRejectsMalformedJson() {
        val failure = assertThrows(RpcException::class.java) {
            Methods.SystemPolicy.decodeParams(JsonPrimitive("not an object"))
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun decodeResultRejectsMalformedJson() {
        val failure = assertThrows(RpcException::class.java) {
            Methods.SystemHello.decodeResult(JsonObject(emptyMap()))
        }

        assertEquals(ErrorCode.PROTOCOL, failure.code)
    }
}
