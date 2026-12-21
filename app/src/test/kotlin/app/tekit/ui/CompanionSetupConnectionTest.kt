package app.tekit.ui

import app.tekit.sharing.PrimarySharingView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class CompanionSetupConnectionTest {
    @Test
    fun successfulSetupReadsTheGrantBeforeLaunchingOnce() = runBlocking {
        val attempt = SetupAttempt()

        attempt.run()

        assertEquals(listOf("retry", "setup complete", "read grant", "connect Inactive"), attempt.events)
    }

    @Test
    fun failedOrUnconfirmedSetupReportsItsResultWithoutReadingTheGrant() = runBlocking {
        for (failure in listOf("setup failed", "setup unconfirmed")) {
            val attempt = SetupAttempt(error = failure)

            attempt.run()

            assertEquals(listOf("retry", failure), attempt.events)
        }
    }

    @Test
    fun ineligibleSetupCompletionReportsInstallationWithoutReadingTheGrant() = runBlocking {
        val attempt = SetupAttempt(eligible = false)

        attempt.run()

        assertEquals(listOf("retry", "setup complete"), attempt.events)
    }

    @Test
    fun sharedPendingAndUnavailableGrantsSkipTheHandoff() = runBlocking {
        for (sharing in listOf(PrimarySharingView.Shared, PrimarySharingView.Pending, PrimarySharingView.Unavailable)) {
            val attempt = SetupAttempt()

            attempt.run { sharing }

            assertEquals(listOf("retry", "setup complete", "read grant"), attempt.events)
        }
    }

    @Test
    fun losingEligibilityDuringTheGrantReadSkipsTheHandoff() = runBlocking {
        val attempt = SetupAttempt()

        attempt.run {
            attempt.eligible = false
            PrimarySharingView.Inactive
        }

        assertEquals(listOf("retry", "setup complete", "read grant"), attempt.events)
    }

    @Test
    fun cancellingTheRequestDuringTheGrantReadSkipsTheHandoff() = runBlocking {
        val attempt = SetupAttempt()
        val read = CompletableDeferred<PrimarySharingView>()
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            attempt.run { withContext(NonCancellable) { read.await() } }
        }

        request.cancel()
        read.complete(PrimarySharingView.Inactive)
        request.join()

        assertEquals(listOf("retry", "setup complete", "read grant"), attempt.events)
    }

    private class SetupAttempt(private val error: String? = null, var eligible: Boolean = true) {
        val events = mutableListOf<String>()

        suspend fun run(readGrant: suspend () -> PrimarySharingView = { PrimarySharingView.Inactive }) {
            runCompanionSetupAndConnect(
                retry = {
                    events += "retry"
                    error
                },
                showSetupResult = { events += it ?: "setup complete" },
                canConnect = { eligible },
                readSharing = {
                    events += "read grant"
                    readGrant()
                },
                connect = { events += "connect $it" },
            )
        }
    }
}
