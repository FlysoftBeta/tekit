package app.tekit.daemon.core

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SystemdLifecycleTest {
    private class FakeLock : SystemdLifecycle.InstanceLock {
        val events = mutableListOf<String>()

        /** The answers of [isHeldElsewhere], one per probe; the last one repeats. */
        var heldElsewhere = listOf(false)
        private var probes = 0

        var yieldRequest: () -> Unit = {}

        override fun serve(onYield: () -> Unit, onAttach: () -> Unit) {
            yieldRequest = onYield
            events += "serve"
        }

        override fun release() {
            events += "release"
        }

        override fun reacquire(timeoutMs: Long): Boolean {
            events += "reacquire"
            return true
        }

        override fun isHeldElsewhere(): Boolean = heldElsewhere[minOf(probes++, heldElsewhere.lastIndex)]
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = FakeLock()
    private val exitCodes = CompletableDeferred<Int>()
    private val lifecycle = SystemdLifecycle(
        scope,
        lock,
        exit = { code ->
            exitCodes.complete(code)
            throw CancellationException("exit $code")
        },
        yieldDrainMs = 300,
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun leaseIsRefusedWhileTheInstanceIsHeld() = runBlocking {
        val exclusive = lifecycle.exclusive("switching", DRAIN_MS)
        assertUnavailable("switching") { lifecycle.lease("installing") {} }
        assertUnavailable("switching") { lifecycle.exclusive("stopping", DRAIN_MS) }
        exclusive.release()
        assertEquals(1, lifecycle.lease("installing") { 1 })
    }

    @Test
    fun exclusiveWaitsForRunningLeases() = runBlocking {
        val leaseRunning = CompletableDeferred<Unit>()
        val finishLease = CompletableDeferred<Unit>()
        val lease = async(Dispatchers.Default) {
            lifecycle.lease("installing") {
                leaseRunning.complete(Unit)
                finishLease.await()
            }
        }
        leaseRunning.await()
        val exclusive = async(Dispatchers.Default) { lifecycle.exclusive("switching", 5_000) }
        delay(100)
        assertFalse(exclusive.isCompleted)
        assertUnavailable("switching") { lifecycle.lease("writing") {} }
        finishLease.complete(Unit)
        lease.await()
        withTimeout(5_000) { exclusive.await() }.release()
    }

    @Test
    fun exclusiveGivesUpWhenLeasesDoNotFinish() = runBlocking {
        val leaseRunning = CompletableDeferred<Unit>()
        val finishLease = CompletableDeferred<Unit>()
        val lease = async(Dispatchers.Default) {
            lifecycle.lease("installing") {
                leaseRunning.complete(Unit)
                finishLease.await()
            }
        }
        leaseRunning.await()
        assertUnavailable("installing") { lifecycle.exclusive("switching", DRAIN_MS) }
        // Nothing was taken: new work is served again.
        assertEquals(2, lifecycle.lease("writing") { 2 })
        finishLease.complete(Unit)
        lease.await()
    }

    @Test
    fun exclusiveWhenFreeWaitsForTheHolder() = runBlocking {
        val first = lifecycle.exclusive("switching", DRAIN_MS)
        val second = async(Dispatchers.Default) { lifecycle.exclusiveWhenFree("resuming", 5_000) }
        delay(100)
        assertFalse(second.isCompleted)
        first.release()
        withTimeout(5_000) { second.await() }.release()
    }

    @Test
    fun failedHandoverTakesTheLockBackAndRecovers() = runBlocking {
        lifecycle.onHandover(
            SystemdLifecycle.HandoverHooks(
                prepare = { lock.events += "prepare" },
                recover = { lock.events += "recover" },
            ),
        )
        val exclusive = lifecycle.exclusive("switching", DRAIN_MS)
        val reason = exclusive.handOver { throw RpcException(ErrorCode.IO_ERROR, "the script failed") }
        assertTrue(reason, reason.contains("the script failed"))
        assertEquals(listOf("prepare", "release", "reacquire", "recover"), lock.events)
        // The instance is still held by the operation that handed over.
        assertUnavailable("switching") { lifecycle.lease("installing") {} }
        exclusive.release()
    }

    @Test
    fun successorThatExitsAtOnceDoesNotCount() = runBlocking {
        lock.heldElsewhere = listOf(true, false)
        val exclusive = lifecycle.exclusive("switching", DRAIN_MS)
        val reason = exclusive.handOver {}
        assertTrue(reason, reason.contains("exited right after it started"))
        assertEquals(listOf("release", "reacquire"), lock.events)
        exclusive.release()
    }

    @Test
    fun concurrentExitsRunTheHooksOnce() = runBlocking {
        val runs = AtomicInteger()
        lifecycle.onExit("counting") {
            runs.incrementAndGet()
            delay(100)
        }
        val exclusive = lifecycle.exclusive("stopping", DRAIN_MS)
        exclusive.exitAfterReply()
        val second = async(Dispatchers.Default) { exclusive.exitNow(3) }
        assertEquals(3, withTimeout(5_000) { exitCodes.await() })
        // The exit scheduled by exitAfterReply fires after its grace and finds the exit under way.
        delay(SystemdLifecycle.REPLY_GRACE_MS + 300)
        assertEquals(1, runs.get())
        second.cancel()
        assertUnavailable("exiting") { lifecycle.lease("installing") {} }
    }

    @Test
    fun hookFailureOfAnyKindSkipsOnlyThatHook() = runBlocking {
        val ran = mutableListOf<String>()
        lifecycle.onExit("rpc") { throw RpcException(ErrorCode.IO_ERROR, "failed") }
        lifecycle.onExit("linkage") { throw LinkageError("hidden api") }
        lifecycle.onExit("runtime") { throw IllegalStateException("broken") }
        lifecycle.onExit("last") { ran += "last" }
        val exclusive = lifecycle.exclusive("stopping", DRAIN_MS)
        exclusive.exitAfterReply { throw IllegalArgumentException("finish failed") }
        assertEquals(0, withTimeout(5_000) { exitCodes.await() })
        assertEquals(listOf("last"), ran)
    }

    @Test
    fun yieldWithoutHolderExitsAfterTheHooks() = runBlocking {
        val ran = mutableListOf<String>()
        lifecycle.onExit("hook") { ran += "hook" }
        lifecycle.start(onAttach = {})
        lock.yieldRequest()
        assertEquals(0, withTimeout(5_000) { exitCodes.await() })
        assertEquals(listOf("hook"), ran)
    }

    @Test
    fun forcedYieldDoesNotRunHooksAlongsideTheHolder() = runBlocking {
        val ran = mutableListOf<String>()
        lifecycle.onExit("hook") { ran += "hook" }
        lifecycle.start(onAttach = {})
        val holder = lifecycle.exclusive("switching", DRAIN_MS)
        lock.yieldRequest()
        assertEquals(0, withTimeout(5_000) { exitCodes.await() })
        assertTrue(ran.isEmpty())
        // The holder's own exit finds the exit already under way.
        val late = async(Dispatchers.Default) { holder.exitNow(7) }
        delay(100)
        assertFalse(late.isCompleted)
        late.cancel()
        assertEquals(0, exitCodes.await())
    }

    @Test
    fun yieldWaitsForTheHolderToRelease() = runBlocking {
        val ran = mutableListOf<String>()
        lifecycle.onExit("hook") { ran += "hook" }
        lifecycle.start(onAttach = {})
        val holder = lifecycle.exclusive("switching", DRAIN_MS)
        lock.yieldRequest()
        delay(50)
        assertFalse(exitCodes.isCompleted)
        holder.release()
        assertEquals(0, withTimeout(5_000) { exitCodes.await() })
        assertEquals(listOf("hook"), ran)
    }

    private suspend fun assertUnavailable(naming: String, block: suspend () -> Unit) {
        try {
            block()
            fail("expected UNAVAILABLE")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.UNAVAILABLE, failure.code)
            assertTrue(failure.message, failure.message.orEmpty().contains(naming))
        }
    }

    private companion object {
        const val DRAIN_MS = 200L
    }
}
