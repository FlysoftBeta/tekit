package app.tekit.daemon.system

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class InstallerSessionTest {
    @Test
    fun abandonsTheCreatedSessionWhenOpeningFails() {
        val openFailure = RpcException(ErrorCode.UNAVAILABLE, "opening session failed")
        var abandonCount = 0

        val failure = runCatching {
            submitInstallSession<Closeable, Unit>(
                open = { throw openFailure },
                abandon = { abandonCount++ },
                prepare = { error("session was not opened") },
                commit = { _, _ -> error("session was not opened") },
            )
        }.exceptionOrNull()

        assertSame(openFailure, failure)
        assertEquals(1, abandonCount)
    }

    @Test
    fun abandonsAndClosesAfterAWriteFailureWhilePreservingThatFailure() {
        val writeFailure = RpcException(ErrorCode.IO_ERROR, "writing APK failed")
        val abandonFailure = IOException("abandon failed")
        val closeFailure = IOException("close failed")

        val failure = runCatching {
            submitInstallSession<Closeable, Unit>(
                open = { Closeable { throw closeFailure } },
                abandon = { throw abandonFailure },
                prepare = { throw writeFailure },
                commit = { _, _ -> error("APK write failed") },
            )
        }.exceptionOrNull()

        assertSame(writeFailure, failure)
        assertEquals(listOf(abandonFailure, closeFailure), writeFailure.suppressed.toList())
    }

    @Test
    fun abandonsAndClosesWhenTheServiceRejectsSubmission() {
        val rejected = RpcException(ErrorCode.PERMISSION_DENIED, "commit rejected", SecurityException())
        val calls = mutableListOf<String>()

        val failure = runCatching {
            submitInstallSession(
                open = { Closeable { calls += "close" } },
                abandon = { calls += "abandon" },
                prepare = {},
                commit = { _, _ ->
                    calls += "commit"
                    throw rejected
                },
            )
        }.exceptionOrNull()

        assertSame(rejected, failure)
        assertEquals(listOf("commit", "abandon", "close"), calls)
    }

    @Test
    fun closesWithoutAbandoningWhenSubmissionHasAnUncertainOutcome() {
        val interrupted = RpcException(ErrorCode.INTERNAL, "commit reply unavailable", RuntimeException())
        val calls = mutableListOf<String>()

        val failure = runCatching {
            submitInstallSession(
                open = { Closeable { calls += "close" } },
                abandon = { calls += "abandon" },
                prepare = {},
                commit = { _, _ ->
                    calls += "commit"
                    throw interrupted
                },
            )
        }.exceptionOrNull()

        assertSame(interrupted, failure)
        assertEquals(listOf("commit", "close"), calls)
    }

    @Test
    fun preservesSuccessfulSubmissionWhenClosingFails() {
        val callback = Any()
        val calls = mutableListOf<String>()

        val submitted = submitInstallSession(
            open = {
                Closeable {
                    calls += "close"
                    throw IOException("close failed")
                }
            },
            abandon = { calls += "abandon" },
            prepare = { callback },
            commit = { _, prepared ->
                calls += "commit"
                assertSame(callback, prepared)
            },
        )

        assertSame(callback, submitted)
        assertEquals(listOf("commit", "close"), calls)
    }
}
