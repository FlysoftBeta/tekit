package app.tekit.daemon

import app.tekit.protocol.DaemonState
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LifecycleTest {
    @Test
    fun startsInStartingAndServes() {
        val lifecycle = lifecycle()

        assertEquals(DaemonState.STARTING, lifecycle.state)
        lifecycle.startServing()
        assertEquals(DaemonState.SERVING, lifecycle.state)
    }

    @Test
    fun startingToServeTwiceIsIdempotent() {
        val lifecycle = lifecycle()
        lifecycle.startServing()

        lifecycle.startServing()

        assertEquals(DaemonState.SERVING, lifecycle.state)
    }

    @Test
    fun exclusiveBeforeServingIsUnavailable() {
        val lifecycle = lifecycle()

        val failure = expectRpc { lifecycle.exclusive("install", 0) }

        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
    }

    @Test
    fun exclusiveWaitsForTheCurrentHolder() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val first = lifecycle.exclusive("install", 0)
        assertEquals(DaemonState.EXCLUSIVE, lifecycle.state)

        val failure = expectRpc { lifecycle.exclusive("update", 50) }
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        assertEquals(DaemonState.EXCLUSIVE, lifecycle.state)

        first.close()
        assertEquals(DaemonState.SERVING, lifecycle.state)
        val second = lifecycle.exclusive("update", 0)
        second.close()
        assertEquals(DaemonState.SERVING, lifecycle.state)
    }

    @Test
    fun closingAnExclusiveTwiceChangesNothing() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val exclusive = lifecycle.exclusive("install", 0)
        exclusive.close()
        lifecycle.startServing()

        exclusive.close()

        assertEquals(DaemonState.SERVING, lifecycle.state)
    }

    @Test
    fun cleanupWaitsForAnActivePassAndBlocksAnotherPass() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val entered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val pass = checkNotNull(lifecycle.tryExclusive("reconcile device policy"))
        val cleanup = thread(isDaemon = true) {
            lifecycle.exclusive("system.dehydrate", 5_000).use {
                entered.countDown()
                releaseCleanup.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertFalse(entered.await(50, TimeUnit.MILLISECONDS))
            pass.close()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNull(lifecycle.tryExclusive("reconcile device policy"))
        } finally {
            pass.close()
            releaseCleanup.countDown()
            cleanup.join(5_000)
        }
        checkNotNull(lifecycle.tryExclusive("reconcile device policy")).close()
    }

    @Test
    fun anExpiredPermitCannotAuthorizeWritesOnAReplacementOperation() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val previous = lifecycle.exclusive("system.policy", 0)
        previous.close()
        lifecycle.exclusive("system.policy", 0).use { current ->
            assertEquals(ErrorCode.UNAVAILABLE, expectRpc { previous.requireActive() }.code)
            current.requireActive()
            lifecycle.beginStopping()
            assertEquals(ErrorCode.UNAVAILABLE, expectRpc { current.requireActive() }.code)
            assertNull(lifecycle.tryExclusive("reconcile device policy"))
        }
    }

    @Test
    fun stopRunsHooksInOrderAndExitsWithZero() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val order = mutableListOf<String>()
        lifecycle.onExit("first") { order += "first" }
        lifecycle.onExit("second") { order += "second" }

        var code = -1
        try {
            lifecycle.stop()
        } catch (failure: ExitCalled) {
            code = failure.code
        }

        assertEquals(0, code)
        assertEquals(listOf("first", "second"), order)
        assertEquals(DaemonState.STOPPING, lifecycle.state)
    }

    @Test
    fun stopIsIdempotent() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val runs = AtomicInteger()
        lifecycle.onExit("once") { runs.incrementAndGet() }

        try {
            lifecycle.stop()
        } catch (failure: ExitCalled) {
            // Expected: the injected exit throws so the test can observe it.
        }
        lifecycle.stop()

        assertEquals(1, runs.get())
    }

    @Test
    fun failingHookIsLoggedAndDoesNotSkipLaterHooks() {
        val logger = RecordingLogger()
        val lifecycle = lifecycle(logger)
        lifecycle.startServing()
        val later = AtomicInteger()
        lifecycle.onExit("broken") { throw IllegalStateException("boom") }
        lifecycle.onExit("later") { later.incrementAndGet() }

        var exited = false
        try {
            lifecycle.stop()
        } catch (failure: ExitCalled) {
            exited = true
        }

        assertTrue(exited)
        assertTrue(later.get() == 1)
        assertEquals(1, logger.errors.size)
    }

    @Test
    fun aSlowHookIsBounded() {
        val lifecycle = lifecycle(hookTimeoutMs = 100L)
        lifecycle.startServing()
        lifecycle.onExit("slow") { Thread.sleep(10_000L) }

        val started = System.nanoTime()
        try {
            lifecycle.stop()
        } catch (failure: ExitCalled) {
            // Expected: the injected exit throws so the test can observe it.
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertTrue("stop waited ${elapsedMs}ms for a slow hook", elapsedMs < 5_000L)
    }

    @Test
    fun stopWinsWhileExclusiveIsHeld() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        lifecycle.exclusive("install", 0)

        try {
            lifecycle.stop()
        } catch (failure: ExitCalled) {
            // The waiter is not part of this test; stop's state transition is.
        }

        assertEquals(DaemonState.STOPPING, lifecycle.state)
    }

    @Test
    fun beginStoppingRefusesNewWritesWithoutExiting() {
        val lifecycle = lifecycle()
        lifecycle.startServing()

        lifecycle.beginStopping()

        assertEquals(DaemonState.STOPPING, lifecycle.state)
        val failure = expectRpc { lifecycle.exclusive("install", 0) }
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
    }

    @Test
    fun finishStopRunsTheHooksOnceAfterBeginStopping() {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val runs = AtomicInteger()
        lifecycle.onExit("once") { runs.incrementAndGet() }
        lifecycle.beginStopping()

        for (attempt in 1..2) {
            try {
                lifecycle.stop()
            } catch (failure: ExitCalled) {
                assertEquals(1, attempt)
            }
        }

        assertEquals(1, runs.get())
        assertEquals(DaemonState.STOPPING, lifecycle.state)
    }

    private fun lifecycle(
        logger: LifecycleLogger = RecordingLogger(),
        hookTimeoutMs: Long = 1_000L,
    ): Lifecycle = Lifecycle(
        exit = { code -> throw ExitCalled(code) },
        logger = logger,
        hookTimeoutMs = hookTimeoutMs,
    )

    private fun expectRpc(block: () -> Unit): RpcException {
        try {
            block()
        } catch (failure: RpcException) {
            return failure
        }
        throw AssertionError("expected an RpcException")
    }

    private class ExitCalled(val code: Int) : RuntimeException()

    private class RecordingLogger : LifecycleLogger {
        val errors = mutableListOf<String>()

        override fun info(message: String) = Unit

        override fun warn(message: String, failure: Throwable?) = Unit

        override fun error(message: String, failure: Throwable?) {
            errors += message
        }
    }
}
