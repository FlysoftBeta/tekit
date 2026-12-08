package app.tekit.daemon.core

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TeardownStopRootdTest {
    @Test
    fun `stopRootd shuts tekrootd down`() = runBlocking {
        var calls = 0
        Teardown.stopRootd { calls++ }
        assertEquals(1, calls)
    }

    @Test
    fun `a failed shutdown is only logged so the daemon still exits`() = runBlocking {
        Teardown.stopRootd { throw RpcException(ErrorCode.UNAVAILABLE, "tekrootd is not reachable") }
    }
}
