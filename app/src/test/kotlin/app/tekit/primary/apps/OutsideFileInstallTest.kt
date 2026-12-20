package app.tekit.primary.apps

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class OutsideFileInstallTest {
    @Test
    fun aMissingReplyReturnsPendingAfterOneRequest() = runBlocking {
        val timeout = RpcException(ErrorCode.TIMEOUT, "no reply")
        var requests = 0

        val result = installOutsideFile("example.app", PackageVersion("1", 1), { error("install is pending") }) {
            requests++
            throw timeout
        }

        assertEquals(OutsideFileInstallResult.Pending(timeout), result)
        assertEquals(1, requests)
    }

    @Test
    fun aDefiniteFailureRemainsAnInstallError() {
        val unavailable = RpcException(ErrorCode.UNAVAILABLE, "no connection")

        val failure = assertThrows(RpcException::class.java) {
            runBlocking {
                installOutsideFile("example.app", null, { emptyList() }) { throw unavailable }
            }
        }

        assertSame(unavailable, failure)
    }

    @Test
    fun aLocalRecordFailurePreservesTheConfirmedInstallAndRestartAdvisory() = runBlocking {
        val failure = OutsideInstallRecordException(IllegalStateException("record could not be saved"))

        val result = installOutsideFile("example.app", PackageVersion("1", 1), { listOf("example.app") }) {
            throw failure
        }

        assertEquals(OutsideFileInstallResult.Installed(restartDevice = true, recordWarning = failure.message), result)
    }
}
