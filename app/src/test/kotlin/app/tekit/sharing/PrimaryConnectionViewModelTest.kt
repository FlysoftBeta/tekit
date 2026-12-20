package app.tekit.sharing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryConnectionViewModelTest {
    @Test
    fun `recreation during preparation keeps the original request and delivers its outcome once`() = runBlocking {
        val preparing = CompletableDeferred<Unit>()
        val releasePreparation = CountDownLatch(1)
        val preparations = AtomicInteger()
        val model = PrimaryConnectionViewModel(
            prepare = {
                preparations.incrementAndGet()
                preparing.complete(Unit)
                check(releasePreparation.await(5, TimeUnit.SECONDS))
                null
            },
            isSharing = { false },
            finishAuthorization = { _, _ -> error("No grant was prepared") },
            scope = this,
        )
        try {
            model.restore(0, null, closeWithoutReceipt = false)
            model.begin(allowExistingConnection = true)
            withTimeout(5_000) { preparing.await() }

            model.restore(0, null, closeWithoutReceipt = true)
            model.begin(allowExistingConnection = true)
            assertEquals(PrimaryConnectionState.Preparing, model.state.value)
            releasePreparation.countDown()

            val completed = model.completed()
            assertEquals(1, preparations.get())
            assertEquals(PrimaryConnectionOutcome.LaunchFailed, completed.outcome)
            assertTrue(model.consume(completed, close = true))
            assertFalse(model.consume(completed, close = true))
            model.begin(allowExistingConnection = true)
            assertEquals(PrimaryConnectionState.Closed, model.state.value)
        } finally {
            model.close()
            releasePreparation.countDown()
        }
    }

    @Test
    fun `verification retains the matching result and ignores late and repeated responses`() = runBlocking {
        val verification = CompletableDeferred<Pair<String, Boolean>>()
        val releaseVerification = CountDownLatch(1)
        val calls = AtomicInteger()
        val model = pendingResult { token, verify ->
            calls.incrementAndGet()
            verification.complete(token to verify)
            check(releaseVerification.await(5, TimeUnit.SECONDS))
            true
        }
        try {
            model.receiveResult(6, accepted = true)
            assertEquals(StatusPairingReceipt(7, "original"), model.receipt)
            model.receiveResult(7, accepted = true)
            assertEquals("original" to true, withTimeout(5_000) { verification.await() })

            model.restore(7, null, closeWithoutReceipt = true)
            model.begin(allowExistingConnection = true)
            model.receiveResult(7, accepted = false)
            assertNull(model.receipt)
            assertEquals(PrimaryConnectionState.Verifying, model.state.value)
            releaseVerification.countDown()

            val completed = model.completed()
            assertEquals(PrimaryConnectionOutcome.Shared, completed.outcome)
            assertEquals(1, calls.get())
            assertTrue(model.consume(completed, close = true))
            assertFalse(model.consume(completed, close = true))
        } finally {
            model.close()
            releaseVerification.countDown()
        }
    }

    @Test
    fun `closing while Android owns the request cleans up without verifying a late result`() = runBlocking {
        val cleanup = CompletableDeferred<Pair<String, Boolean>>()
        val model = pendingResult { token, verify ->
            cleanup.complete(token to verify)
            false
        }

        model.close()
        model.receiveResult(7, accepted = true)

        assertEquals("original" to false, withTimeout(5_000) { cleanup.await() })
        assertEquals(PrimaryConnectionState.Closed, model.state.value)
    }

    @Test
    fun `a canceled Android result discards the request and returns the page to idle`() = runBlocking {
        val cleanup = CompletableDeferred<Pair<String, Boolean>>()
        val model = pendingResult { token, verify ->
            cleanup.complete(token to verify)
            false
        }
        try {
            model.receiveResult(7, accepted = false)
            val completed = model.completed()
            assertEquals("original" to false, withTimeout(5_000) { cleanup.await() })
            assertEquals(PrimaryConnectionOutcome.Cancelled, completed.outcome)
            assertTrue(model.consume(completed, close = false))
            assertEquals(PrimaryConnectionState.Idle, model.state.value)
        } finally {
            model.close()
        }
    }

    @Test
    fun `a matching Android success requires verification of its grant`() = runBlocking {
        val model = pendingResult { _, _ -> false }
        try {
            model.receiveResult(7, accepted = true)
            assertEquals(PrimaryConnectionOutcome.Unverified, model.completed().outcome)
        } finally {
            model.close()
        }
    }

    @Test
    fun `restored waiting request expires on its original deadline without an Android result`() = runBlocking {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val model = pendingResult(nowMs = { DEADLINE - 1 }) { token, verify ->
            calls.add(token to verify)
            true
        }
        try {
            val completed = model.completed()
            assertEquals(PrimaryConnectionOutcome.Expired, completed.outcome)
            assertNull(model.receipt)
            model.receiveResult(7, accepted = true)
            assertEquals(listOf("original" to false), calls)
            assertTrue(model.consume(completed, close = true))
            assertEquals(PrimaryConnectionState.Closed, model.state.value)
        } finally {
            model.close()
        }
    }

    @Test
    fun `restoring after the deadline does not wait for a result or consume a replacement grant`() = runBlocking {
        val replacement = OutgoingStatusGrant("replacement", DEADLINE + 500, confirmed = false)
        var record: OutgoingStatusGrant? = replacement
        val calls = mutableListOf<Pair<String, Boolean>>()
        val model = pendingResult(nowMs = { DEADLINE + 1 }) { token, verify ->
            calls.add(token to verify)
            if (record?.canDiscard(token) == true) record = null
            false
        }
        try {
            model.receiveResult(7, accepted = true)
            assertEquals(PrimaryConnectionOutcome.Expired, model.completed().outcome)
            assertEquals(listOf("original" to false), calls)
            assertEquals(replacement, record)
        } finally {
            model.close()
        }
    }

    @Test
    fun `result delivered at the deadline expires even when the timer has not run`() = runBlocking {
        var now = DEADLINE - PAIRING_WINDOW_MS
        val calls = mutableListOf<Pair<String, Boolean>>()
        val model = pendingResult(nowMs = { now }) { token, verify ->
            calls.add(token to verify)
            false
        }
        try {
            now = DEADLINE
            model.receiveResult(8, accepted = true)
            assertEquals(StatusPairingReceipt(7, "original"), model.receipt)
            model.receiveResult(7, accepted = true)
            model.receiveResult(7, accepted = true)
            assertEquals(PrimaryConnectionOutcome.Expired, model.completed().outcome)
            assertEquals(listOf("original" to false), calls)
        } finally {
            model.close()
        }
    }

    private suspend fun PrimaryConnectionViewModel.completed(): PrimaryConnectionState.Completed =
        withTimeout(5_000) { state.filterIsInstance<PrimaryConnectionState.Completed>().first() }

    private fun CoroutineScope.pendingResult(
        nowMs: () -> Long = { DEADLINE - 10_000 },
        finishAuthorization: (String, Boolean) -> Boolean,
    ): PrimaryConnectionViewModel = PrimaryConnectionViewModel(
        prepare = { error("The restored request already has a grant") },
        isSharing = { error("Verification must check the request's grant") },
        finishAuthorization = finishAuthorization,
        scope = this,
        nowMs = nowMs,
    ).apply { restore(7, "original", closeWithoutReceipt = true, deadlineMs = DEADLINE) }

    private companion object {
        const val DEADLINE = 150_000L
    }
}
