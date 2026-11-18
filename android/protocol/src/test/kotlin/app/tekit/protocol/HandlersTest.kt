package app.tekit.protocol

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HandlersTest {
    private val handlers = Handlers()
    private val method = Methods.AdbResolveUid
    private val params = buildJsonObject {
        put("packageName", "test.app")
        put("userId", 10)
    }

    @Test
    fun dispatchesTypedHandler() = runTest {
        handlers.on(method) { request ->
            assertEquals(ResolveUidParams("test.app", 10), request)
            ResolveUidResult(request.packageName, 1_010_042)
        }

        val result = buildJsonObject {
            put("packageName", "test.app")
            put("uid", 1_010_042)
        }
        assertEquals(Frame.Response(42, result), handlers.dispatch(42, method.name, params))
    }

    @Test
    fun unknownMethodReturnsUnknownMethod() = runTest {
        assertFailure(ErrorCode.UNKNOWN_METHOD, handlers.dispatch(42, method.name, params))
    }

    @Test
    fun malformedParamsReturnBadRequest() = runTest {
        handlers.on(method) { throw AssertionError("Malformed params reached the handler") }
        val missingUserId = buildJsonObject { put("packageName", "test.app") }

        assertFailure(ErrorCode.BAD_REQUEST, handlers.dispatch(42, method.name, missingUserId))
    }

    @Test
    fun rpcExceptionKeepsItsCodeAndMessage() = runTest {
        handlers.on(method) { throw RpcException(ErrorCode.NOT_FOUND, "package missing") }

        assertEquals(
            Frame.Failure(42, RpcError(ErrorCode.NOT_FOUND, "package missing")),
            handlers.dispatch(42, method.name, params),
        )
    }

    @Test
    fun unexpectedExceptionReturnsInternal() = runTest {
        handlers.on(method) { throw IllegalStateException("handler failed") }

        assertFailure(ErrorCode.INTERNAL, handlers.dispatch(42, method.name, params))
    }

    @Test
    fun rejectsDuplicateRegistration() = runTest {
        val result = ResolveUidResult("test.app", 1_010_042)
        handlers.on(method) { result }

        assertThrows(IllegalArgumentException::class.java) {
            handlers.onRaw(method.name) { error("Duplicate handler was installed") }
        }
        assertEquals(
            Frame.Response(42, encodeJson(method.result, result)),
            handlers.dispatch(42, method.name, params),
        )
    }

    private fun assertFailure(code: ErrorCode, frame: Frame) {
        val failure = frame as? Frame.Failure ?: throw AssertionError("Expected failure, got $frame")
        assertEquals(42L, failure.id)
        assertEquals(code, failure.error.code)
    }
}
