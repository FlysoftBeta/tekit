package app.tekit.daemon

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffTest {
    private val handoff = Handoff(pollMs = 5)

    @Test
    fun aYieldRequestHandsTheInstanceOver() {
        assertTrue(handoff.run(5_000, start = { handoff.onYieldRequested() }, isAlive = { true }))
    }

    @Test
    fun aReplacementThatExitsLeavesTheHolderInPlace() {
        assertFalse(handoff.run(5_000, start = {}, isAlive = { false }))
        assertFalse(handoff.onYieldRequested())
    }

    @Test
    fun aSilentReplacementTimesOutAndAnotherHandoffMayStart() {
        assertFalse(handoff.run(20, start = {}, isAlive = { true }))
        assertTrue(handoff.run(5_000, start = { handoff.onYieldRequested() }, isAlive = { true }))
    }

    @Test
    fun aFailedStartClosesTheHandoff() {
        val failure = runCatching {
            handoff.run(5_000, start = { throw IOException("no process") }, isAlive = { true })
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertFalse(handoff.onYieldRequested())
    }

    @Test
    fun aSecondCallerSharesTheOutcomeWithoutStartingAProcess() {
        val started = CountDownLatch(1)
        val starts = AtomicInteger()
        val executor = Executors.newFixedThreadPool(2)
        try {
            val start = {
                starts.incrementAndGet()
                started.countDown()
            }
            val first = executor.submit<Boolean> { handoff.run(5_000, start) { true } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val second = executor.submit<Boolean> { handoff.run(5_000, start) { true } }

            assertTrue(handoff.onYieldRequested())

            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertTrue(second.get(5, TimeUnit.SECONDS))
            assertEquals(1, starts.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun aSpawnedReplacementAlwaysTakesOver() {
        for (holder in listOf(null, 100, 101, 102)) {
            assertEquals(
                HeldLockAction.TAKE_OVER,
                heldLockAction(StartMode.DAEMON, holder, 101, ownTarget = 10),
            )
        }
    }

    @Test
    fun anActivationReplacesOnlyAnOlderOrUnknownHolder() {
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, null, 101, holderTarget = 10, ownTarget = 10),
        )
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, 100, 101, holderTarget = 10, ownTarget = 10),
        )
        assertEquals(
            HeldLockAction.REATTACH,
            heldLockAction(StartMode.BOOT, 101, 101, holderTarget = 10, ownTarget = 10),
        )
        assertEquals(
            HeldLockAction.REATTACH,
            heldLockAction(StartMode.BOOT, 102, 101, holderTarget = 10, ownTarget = 10),
        )
    }

    @Test
    fun anActivationForAnotherUserTakesTheInstance() {
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, 101, 101, holderTarget = 0, ownTarget = 10),
        )
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, 101, 101, holderTarget = 10, ownTarget = 11),
        )
    }

    @Test
    fun anActivationTakesOverAHolderThatCannotReportItsUser() {
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, 101, 101, holderTarget = null, ownTarget = 10),
        )
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, 101, 101, holderTarget = null, ownTarget = 11),
        )
    }

    @Test
    fun anActivationForTheSameTargetKeepsACompatibleHolder() {
        assertEquals(
            HeldLockAction.REATTACH,
            heldLockAction(StartMode.BOOT, 101, 101, holderTarget = 10, ownTarget = 10),
        )
        assertEquals(
            HeldLockAction.TAKE_OVER,
            heldLockAction(StartMode.BOOT, 100, 101, holderTarget = 10, ownTarget = 10),
        )
    }
}
