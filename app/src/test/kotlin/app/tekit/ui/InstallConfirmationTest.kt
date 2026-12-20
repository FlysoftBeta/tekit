package app.tekit.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class InstallConfirmationTest {
    @Test(timeout = 5_000L)
    fun aLateObserverCanLaunchThePendingPromptOnce() = runBlocking {
        val confirmation = InstallConfirmation<String>()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { confirmation.awaitLaunch("prompt") }
        val request = confirmation.pending.filterNotNull().first()
        val launches = mutableListOf<String>()

        confirmation.launch(request) {
            assertFalse(awaiting.isCompleted)
            launches.add(it)
        }
        confirmation.launch(request) { launches.add(it) }
        awaiting.await()

        assertEquals(listOf("prompt"), launches)
        assertNull(confirmation.pending.value)
    }

    @Test(timeout = 5_000L)
    fun aCancelledRequestCannotLaunchOrConsumeTheNextPrompt() = runBlocking {
        val confirmation = InstallConfirmation<String>()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { confirmation.awaitLaunch("old prompt") }
        val stale = checkNotNull(confirmation.pending.value)

        cancelled.cancel()
        confirmation.launch(stale) { error("A cancelled request reached Android") }
        cancelled.join()
        assertNull(confirmation.pending.value)

        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { confirmation.awaitLaunch("new prompt") }
        val current = checkNotNull(confirmation.pending.value)
        confirmation.launch(stale) { error("A stale observer launched an old prompt") }
        assertSame(current, confirmation.pending.value)
        confirmation.launch(current) { assertEquals("new prompt", it) }
        awaiting.await()
    }

    @Test(timeout = 5_000L)
    fun aLaunchFailureCompletesTheWaitAndClearsThePrompt() = runBlocking {
        val confirmation = InstallConfirmation<String>()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { confirmation.awaitLaunch("prompt") }
        }
        val request = checkNotNull(confirmation.pending.value)
        val failure = IllegalStateException("could not launch prompt")

        confirmation.launch(request) { throw failure }

        val reported = checkNotNull(awaiting.await().exceptionOrNull())
        assertEquals(failure.javaClass, reported.javaClass)
        assertEquals(failure.message, reported.message)
        assertNull(confirmation.pending.value)
        confirmation.launch(request) { error("The failed request was offered again") }
    }
}
