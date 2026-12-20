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
    private val stops = AtomicInteger()

    @Test
    fun aYieldWithoutARestartStopsTheHolder() {
        requestYield()

        assertEquals(1, stops.get())
    }

    @Test
    fun aReplacementThatExitsLeavesTheHolderInPlace() {
        assertFalse(handoff.run(5_000, start = {}, isAlive = { false }))
        assertEquals(0, stops.get())
        requestYield()
        assertEquals(1, stops.get())
    }

    @Test
    fun aSilentReplacementTimesOutAndAnotherHandoffMayStart() {
        assertFalse(handoff.run(20, start = {}, isAlive = { true }))
        assertTrue(handoff.run(5_000, start = ::requestYield, isAlive = { true }))
        assertEquals(0, stops.get())
    }

    @Test
    fun aFailedStartClosesTheHandoff() {
        val failure = runCatching {
            handoff.run(5_000, start = { throw IOException("no process") }, isAlive = { true })
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(0, stops.get())
        requestYield()
        assertEquals(1, stops.get())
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

            requestYield()

            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertTrue(second.get(5, TimeUnit.SECONDS))
            assertEquals(1, starts.get())
            assertEquals(0, stops.get())
        } finally {
            executor.shutdownNow()
        }
    }

    private fun requestYield() {
        handoff.onYieldRequested { stops.incrementAndGet() }
    }
}
