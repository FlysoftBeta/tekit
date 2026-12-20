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
import org.junit.Assert.assertNull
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
    fun `cancelling during the persisted grant check discards the grant`() =
        verifyFinalGrantDecision(cancelReceiver = true)

    @Test
    fun `an active receiver keeps the verified persisted grant`() = verifyFinalGrantDecision(cancelReceiver = false)

    private fun verifyFinalGrantDecision(cancelReceiver: Boolean) = runBlocking {
        val model = ProfileStatusGrantViewModel()
        val uri = "content://10@app.tekit.status-sharing/preferences/10/c9c4806a-0cea-4070-b79f-e7beced9d577"
        val attempt = IncomingStatusApproval(uri)
        var reservation: IncomingStatusApproval? = attempt
        var recordedUri: String? = uri
        var pendingRelease: String? = null
        var persisted = true
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decision = CompletableDeferred<StatusGrantAcceptance>()
        try {
            val acceptance = model.accept { stillAccepting ->
                acceptStatusGrant(
                    tryAccept = {
                        val accepted = attempt.canComplete(
                            current = reservation,
                            recordedUri = recordedUri,
                            verifyGrant = {
                                started.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                                persisted
                            },
                            stillAccepting = stillAccepting,
                        )
                        if (accepted) reservation = null
                        accepted
                    },
                    discard = {
                        assertSame(attempt, reservation)
                        reservation = null
                        assertTrue(revokeStatusGrant(
                            blockReads = {
                                pendingRelease = recordedUri
                                recordedUri = null
                                true
                            },
                            release = {
                                assertNull(recordedUri)
                                assertEquals(uri, pendingRelease)
                                persisted = false
                            },
                            clearRecord = {
                                pendingRelease = null
                                true
                            },
                        ))
                    },
                ).also { decision.complete(it) }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            if (cancelReceiver) model.cancelAcceptance()
            release.countDown()

            val expected = if (cancelReceiver) StatusGrantAcceptance.Failed else StatusGrantAcceptance.Accepted
            assertEquals(expected, withTimeout(5_000) { decision.await() })
            withTimeout(5_000) { acceptance.join() }
            assertEquals(cancelReceiver, acceptance.isCancelled)
            assertNull(reservation)
            assertEquals(if (cancelReceiver) null else uri, recordedUri)
            assertNull(pendingRelease)
            assertEquals(!cancelReceiver, persisted)
        } finally {
            model.cancelAcceptance()
            release.countDown()
        }
    }
}
