package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorsTest {
    private val mayHaveExecuted = mapOf(
        ErrorCode.UNAVAILABLE to false,
        ErrorCode.BAD_REQUEST to false,
        ErrorCode.UNKNOWN_METHOD to false,
        ErrorCode.NOT_FOUND to false,
        ErrorCode.PERMISSION_DENIED to false,
        ErrorCode.PROTOCOL to false,
        ErrorCode.TIMEOUT to true,
        ErrorCode.DISCONNECTED to true,
        ErrorCode.IO_ERROR to true,
        ErrorCode.INTERNAL to true,
    )

    @Test
    fun mayHaveExecutedMatchesEveryCode() {
        assertEquals(ErrorCode.entries.toSet(), mayHaveExecuted.keys)

        mayHaveExecuted.forEach { (code, expected) ->
            assertEquals("mayHaveExecuted of $code", expected, code.mayHaveExecuted)
        }
    }

    @Test
    fun transientIsThePeerNotAnswering() {
        val actual = ErrorCode.entries.filter { it.transient }.toSet()

        assertEquals(setOf(ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED, ErrorCode.TIMEOUT), actual)
    }

    @Test
    fun describeKeepsTheCauseChain() {
        val failure = RpcException(ErrorCode.INTERNAL, "install failed", IllegalStateException("session closed"))

        assertEquals("install failed <- IllegalStateException: session closed", failure.describe())
    }

    @Test
    fun rpcExceptionToErrorKeepsItsCodeAndMessage() {
        val error = RpcException(ErrorCode.NOT_FOUND, "missing row").toError()

        assertEquals(RpcError(ErrorCode.NOT_FOUND, "missing row"), error)
    }
}
