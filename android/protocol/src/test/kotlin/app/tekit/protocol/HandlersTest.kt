package app.tekit.protocol

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HandlersTest {
    private val handlers = Handlers()
    private val method = Methods.SystemdMdmRemove
    private val params = buildJsonObject { put("packageName", "test.app") }
    private val result = MdmDeleteResult(storeDeleted = 1, serviceDeleted = 2)

    @Test
    fun dispatchesTypedHandler() = runTest {
        handlers.on(method) { request ->
            assertEquals(PackageParams("test.app"), request)
            result
        }

        val encoded = buildJsonObject {
            put("storeDeleted", 1)
            put("serviceDeleted", 2)
        }
        assertEquals(Frame.Response(42, encoded), handlers.dispatch(42, method.name, params))
    }

    @Test
    fun unknownMethodReturnsUnknownMethod() = runTest {
        assertFailure(ErrorCode.UNKNOWN_METHOD, handlers.dispatch(42, method.name, params))
    }

    @Test
    fun malformedParamsReturnBadRequest() = runTest {
        handlers.on(method) { throw AssertionError("Malformed params reached the handler") }
        val missingPackage = buildJsonObject { put("unrelated", "value") }

        assertFailure(ErrorCode.BAD_REQUEST, handlers.dispatch(42, method.name, missingPackage))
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
