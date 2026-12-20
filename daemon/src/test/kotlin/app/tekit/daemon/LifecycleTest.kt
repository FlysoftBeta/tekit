package app.tekit.daemon

import app.tekit.protocol.DaemonState
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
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
    fun delayedStopClosesTheExclusiveGateAndCleansUpOnce() = runBlocking {
        val lifecycle = lifecycle(hookTimeoutMs = 5_000L)
        val hookRuns = AtomicInteger()
        val hookStarted = CompletableDeferred<Long>()
        val releaseHook = CountDownLatch(1)
        val exitCode = CompletableDeferred<Int>()
        val exitCalls = AtomicInteger()
        val exitHandler = CoroutineExceptionHandler { _, failure ->
            if (failure is ExitCalled) {
                exitCalls.incrementAndGet()
                exitCode.complete(failure.code)
            } else {
                exitCode.completeExceptionally(failure)
            }
        }
        lifecycle.onExit("cleanup") {
            hookRuns.incrementAndGet()
            hookStarted.complete(System.nanoTime())
            releaseHook.await(5, TimeUnit.SECONDS)
        }
        lifecycle.startServing()
        val active = lifecycle.exclusive("install", 0)

        supervisorScope {
            val scope = CoroutineScope(coroutineContext + Dispatchers.Default + exitHandler)
            val graceMs = 50L
            val scheduledAt = System.nanoTime()
            lifecycle.stopAfterReply(scope, graceMs)
            lifecycle.stopAfterReply(scope, graceMs)
            try {
                assertEquals(DaemonState.STOPPING, lifecycle.state)
                val denied = expectRpc { lifecycle.exclusive("update", 0) }
                assertEquals(ErrorCode.UNAVAILABLE, denied.code)

                val startedAt = withTimeout(5_000L) { hookStarted.await() }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(startedAt - scheduledAt)
                assertTrue("cleanup started after ${elapsedMs}ms", elapsedMs >= graceMs)

                lifecycle.stop()
                active.close()
                assertEquals(DaemonState.STOPPING, lifecycle.state)
            } finally {
                releaseHook.countDown()
            }
            assertEquals(0, withTimeout(5_000L) { exitCode.await() })
        }

        assertEquals(1, hookRuns.get())
        assertEquals(1, exitCalls.get())
    }

    @Test
    fun successfulRestartWaitsForBothReplyWindowsAndCleansUpOnce() = runBlocking {
        val lifecycle = lifecycle()
        val hookRuns = AtomicInteger()
        var restartedAt = 0L
        var cleanupAt = 0L
        lifecycle.onExit("cleanup") {
            cleanupAt = System.nanoTime()
            hookRuns.incrementAndGet()
        }
        lifecycle.startServing()

        val graceMs = 50L
        val scheduledAt = System.nanoTime()
        val exit = try {
            withTimeout(5_000L) {
                lifecycle.restartAfterReply(this, graceMs) {
                    assertEquals(DaemonState.SERVING, lifecycle.state)
                    restartedAt = System.nanoTime()
                    true
                }
            }
            throw AssertionError("successful restart did not stop the instance")
        } catch (failure: ExitCalled) {
            failure
        }

        assertEquals(0, exit.code)
        assertEquals(DaemonState.STOPPING, lifecycle.state)
        val restartDelayMs = TimeUnit.NANOSECONDS.toMillis(restartedAt - scheduledAt)
        val cleanupDelayMs = TimeUnit.NANOSECONDS.toMillis(cleanupAt - restartedAt)
        assertTrue("restart started after ${restartDelayMs}ms", restartDelayMs >= graceMs)
        assertTrue("cleanup started after ${cleanupDelayMs}ms", cleanupDelayMs >= graceMs)
        lifecycle.stop()
        assertEquals(1, hookRuns.get())
    }

    @Test
    fun failedRestartLeavesTheExclusiveGateOpen() = runBlocking {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        var attempts = 0

        withTimeout(5_000L) {
            lifecycle.restartAfterReply(this, graceMs = 0L) {
                attempts++
                false
            }
        }

        assertEquals(1, attempts)
        assertEquals(DaemonState.SERVING, lifecycle.state)
        lifecycle.exclusive("update", 0).close()
    }

    @Test
    fun cancellingTheReplyWindowDoesNotRestart() = runBlocking {
        val lifecycle = lifecycle()
        lifecycle.startServing()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.restartAfterReply(this, graceMs = Long.MAX_VALUE) {
                throw AssertionError("cancelled restart ran")
            }
        }
        yield()
        pending.cancelAndJoin()

        assertEquals(DaemonState.SERVING, lifecycle.state)
    }

    @Test
    fun scheduledRestartDoesNotRunWhenTheInstanceIsStopping() = runBlocking {
        val lifecycle = lifecycle()
        lifecycle.startServing()

        withTimeout(5_000L) {
            lifecycle.restartAfterReply(this, graceMs = 0L) {
                throw AssertionError("stopping instance restarted")
            }
            try {
                lifecycle.stop()
            } catch (failure: ExitCalled) {
                assertEquals(0, failure.code)
            }
        }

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
