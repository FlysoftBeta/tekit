package app.tekit.primary.apps

import android.content.pm.PackageInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileInstallResultTest {
    @Test(timeout = 5_000L)
    fun aMissingInstallerCallbackLeavesTheInstallUnconfirmed() {
        val results = Channel<Int>()

        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            runBlocking { results.awaitProfileInstallCallback(timeoutMs = 1L) }
        }
    }

    @Test(timeout = 5_000L)
    fun anInstallerAbortCallbackReportsCancellation() = runBlocking {
        val results = Channel<Int>()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { results.awaitProfileInstallCallback() }

        results.send(PackageInstaller.STATUS_FAILURE_ABORTED)

        assertEquals(ProfileInstallFailure.CANCELLED, profileInstallFailure(awaiting.await()))
    }

    @Test(timeout = 5_000L)
    fun cancellingTheCallbackWaitPreservesCoroutineCancellation() = runBlocking {
        val results = Channel<Int>()
        val outcome = CompletableDeferred<Throwable?>()
        val awaiting = launch(start = CoroutineStart.UNDISPATCHED) {
            outcome.complete(runCatching { results.awaitProfileInstallCallback() }.exceptionOrNull())
        }

        awaiting.cancel(CancellationException("install window closed"))

        val failure = outcome.await()
        assertTrue(failure is CancellationException)
        assertEquals("install window closed", failure?.message)
    }
}
