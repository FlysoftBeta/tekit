package app.tekit.protocol

import java.io.Closeable
import java.io.PipedInputStream
import java.io.PipedOutputStream
import org.junit.Assert.assertEquals

internal class TestTransportPair : Closeable {
    private val leftInput = PipedInputStream()
    private val rightInput = PipedInputStream()
    private val leftOutput = PipedOutputStream(rightInput)
    private val rightOutput = PipedOutputStream(leftInput)

    val left = StreamTransport(leftInput, leftOutput) { close() }
    val right = StreamTransport(rightInput, rightOutput) { close() }

    override fun close() {
        try {
            leftOutput.close()
        } finally {
            rightOutput.close()
        }
    }
}

internal suspend fun assertRpcError(expected: ErrorCode, block: suspend () -> Any?): RpcException {
    val failure = try {
        block()
        throw AssertionError("Expected RpcException($expected)")
    } catch (error: RpcException) {
        error
    }
    assertEquals(expected, failure.code)
    return failure
}
