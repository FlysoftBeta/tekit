package app.tekit.sharing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStatusGrantViewModelTest {
    @Test
    fun `a replacement observer receives the existing grant result`() = runBlocking {
        val model = ProfileStatusGrantViewModel()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val acceptance = model.accept {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                StatusGrantAcceptance.Accepted
            }
            val originalObserver = async(start = CoroutineStart.UNDISPATCHED) { acceptance.await() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            originalObserver.cancelAndJoin()

            val retainedAcceptance = model.accept { error("Grant acceptance already underway") }
            assertSame(acceptance, retainedAcceptance)
            release.countDown()

            assertEquals(StatusGrantAcceptance.Accepted, withTimeout(5_000) { retainedAcceptance.await() })
        } finally {
            model.cancelAcceptance()
            release.countDown()
        }
    }

    @Test
    fun `cancelling acceptance prevents an in flight operation from completing`() = runBlocking {
        val model = ProfileStatusGrantViewModel()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allowedToComplete = CompletableDeferred<Boolean>()
        try {
            val acceptance = model.accept { stillAccepting ->
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                val allowed = stillAccepting()
                allowedToComplete.complete(allowed)
                if (allowed) StatusGrantAcceptance.Accepted else StatusGrantAcceptance.Failed
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            model.cancelAcceptance()
            release.countDown()

            assertFalse(withTimeout(5_000) { allowedToComplete.await() })
            assertTrue(acceptance.isCancelled)
        } finally {
            model.cancelAcceptance()
            release.countDown()
        }
    }
}
