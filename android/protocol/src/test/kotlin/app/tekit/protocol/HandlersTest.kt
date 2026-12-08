package app.tekit.protocol

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HandlersTest {
    private val unexpected = mutableListOf<Throwable>()
    private val handlers = Handlers { _, failure -> unexpected += failure }
    private val method = Methods.SystemdMdmRemove
    private val params = buildJsonObject { put("packageName", "test.app") }

    @Test
    fun dispatchesTypedHandler() = runTest {
        var received: PackageParams? = null
        handlers.on(method) { request ->
            received = request
            Unit
        }

        assertEquals(Frame.Response(42, buildJsonObject { }), handlers.dispatch(42, method.name, params))
        assertEquals(PackageParams("test.app"), received)
    }

    @Test
    fun guardConvertsOutcomesLikeDispatch() = runTest {
        assertEquals(Frame.Response(42, buildJsonObject { }), handlers.guard(42, "x") { buildJsonObject { } })
        assertEquals(
            Frame.Failure(42, RpcError(ErrorCode.IO_ERROR, "disk")),
            handlers.guard(42, "x") { throw RpcException(ErrorCode.IO_ERROR, "disk") },
        )
        assertFailure(ErrorCode.INTERNAL, handlers.guard(42, "x") { throw IllegalStateException("boom") })
        assertEquals(1, unexpected.size)
    }

    @Test
    fun appListMethodsAreBridgeOnly() = runTest {
        assertFailure(
            ErrorCode.UNKNOWN_METHOD,
            handlers.dispatch(42, Methods.SystemdAppListPlan.name, buildJsonObject { }),
        )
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
        val thrown = IllegalStateException("handler failed", java.io.IOException("disk gone"))
        handlers.on(method) { throw thrown }

        val frame = handlers.dispatch(42, method.name, params)

        assertFailure(ErrorCode.INTERNAL, frame)
        assertEquals(
            "${method.name}: IllegalStateException: handler failed ← IOException: disk gone",
            (frame as Frame.Failure).error.message,
        )
        assertEquals(listOf<Throwable>(thrown), unexpected)
    }

    @Test
    fun describeKeepsRpcMessageAndAddsNewCauses() {
        val failure = RpcException(
            ErrorCode.IO_ERROR,
            "could not read state",
            java.io.IOException("java.io.FileNotFoundException: state (EACCES)", java.io.FileNotFoundException("state (EACCES)")),
        )

        assertEquals(
            "could not read state ← IOException: java.io.FileNotFoundException: state (EACCES)",
            failure.describe(),
        )
    }

    @Test
    fun rejectsDuplicateRegistration() = runTest {
        handlers.on(method) { Unit }

        assertThrows(IllegalArgumentException::class.java) {
            handlers.onRaw(method.name) { error("Duplicate handler was installed") }
        }
        assertEquals(
            Frame.Response(42, encodeJson(method.result, Unit)),
            handlers.dispatch(42, method.name, params),
        )
    }

    private fun assertFailure(code: ErrorCode, frame: Frame) {
        val failure = frame as? Frame.Failure ?: throw AssertionError("Expected failure, got $frame")
        assertEquals(42L, failure.id)
        assertEquals(code, failure.error.code)
    }
}
