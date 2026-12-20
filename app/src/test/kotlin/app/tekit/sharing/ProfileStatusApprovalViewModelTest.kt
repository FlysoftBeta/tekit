package app.tekit.sharing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStatusApprovalViewModelTest {
    @Test
    fun `a replacement observer receives the existing approval result`() = runBlocking {
        val model = ProfileStatusApprovalViewModel()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val approval = model.approve { stillApproving ->
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                stillApproving()
            }
            val originalObserver = async(start = CoroutineStart.UNDISPATCHED) { approval.await() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            originalObserver.cancelAndJoin()

            val retainedApproval = checkNotNull(model.approval)
            assertSame(approval, retainedApproval)
            assertSame(approval, model.approve { error("Approval already underway") })
            release.countDown()

            assertTrue(withTimeout(5_000) { retainedApproval.await() })
            assertSame(approval, model.approval)
        } finally {
            model.cancelApproval()
            release.countDown()
        }
    }

    @Test
    fun `cancelling approval prevents an in flight operation from completing`() = runBlocking {
        val model = ProfileStatusApprovalViewModel()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allowedToComplete = CompletableDeferred<Boolean>()
        try {
            val approval = model.approve { stillApproving ->
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                val allowed = stillApproving()
                allowedToComplete.complete(allowed)
                allowed
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            model.cancelApproval()
            release.countDown()

            assertFalse(withTimeout(5_000) { allowedToComplete.await() })
            assertTrue(approval.isCancelled)
        } finally {
            model.cancelApproval()
            release.countDown()
        }
    }
}
