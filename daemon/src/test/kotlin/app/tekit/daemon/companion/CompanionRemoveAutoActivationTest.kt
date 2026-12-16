package app.tekit.daemon.companion

import app.tekit.daemon.ensure.clearAutoActivationMirror
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionRemoveAutoActivationTest {
    @Test
    fun removesTheMainUserAutoActivationMirror() {
        var stored: String? = "1"
        val writes = mutableListOf<String?>()

        val cleared = clearAutoActivationMirror(
            read = { stored },
            write = { value ->
                writes += value
                stored = value
            },
        )

        assertTrue(cleared)
        assertEquals(listOf<String?>(null), writes)
    }

    @Test
    fun anAbsentMirrorNeedsNoWrite() {
        val writes = mutableListOf<String?>()

        val cleared = clearAutoActivationMirror(
            read = { null },
            write = { value -> writes += value },
        )

        assertFalse(cleared)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun aCleanupFailurePropagatesToTheRemoveReport() {
        val failure = RpcException(ErrorCode.PERMISSION_DENIED, "refused")

        val thrown = runCatching {
            clearAutoActivationMirror(
                read = { "1" },
                write = { throw failure },
            )
        }.exceptionOrNull()

        assertEquals(failure, thrown)
    }
}
