package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The life of this teksystemd instance and the one place it ends. Work that changes the device takes
 * a [lease]; work that must not overlap with any of it (switching releases, uninstalling tekit,
 * stopping, yielding to a new deployment, replacing tekrootd) takes the instance [exclusive]ly:
 * new leases are refused while running leases drain, then the holder runs alone. The process exits
 * only through an [Exclusive], after the exit hooks have put temporary device state back.
 */
internal class SystemdLifecycle(
    private val scope: CoroutineScope,
    private val lock: InstanceLock,
    private val exit: (Int) -> Nothing = ::exitProcess,
    private val yieldDrainMs: Long = YIELD_DRAIN_MS,
) {
    /** The instance lock as the lifecycle uses it; [SystemdLock] is the process-wide one. */
    interface InstanceLock {
        /**
         * Serves requests while held: [onYield] runs when a new deployment asks to take over,
         * [onAttach] when the App asks this instance to attach to it.
         */
        fun serve(onYield: () -> Unit, onAttach: () -> Unit)

        fun release()

        /** Takes the lock back after [release]; false when another instance holds it by then. */
        fun reacquire(timeoutMs: Long): Boolean

        /** Whether another process holds the lock; only meaningful after [release]. */
        fun isHeldElsewhere(): Boolean
    }

    private sealed interface State {
        data object Serving : State

        /** [operation] waits for the running leases to finish; new ones are refused. */
        class Draining(val operation: String) : State

        class Exclusive(val operation: String) : State

        /** The exit is decided and new work is refused; the exit sequence has not begun. */
        data object Exiting : State

        /** The exit hooks run or are about to; only one caller ever gets here. */
        data object Terminating : State
    }

    private fun State.isExiting() = this == State.Exiting || this == State.Terminating

    /** Whether [terminate] runs the exit hooks. */
    private enum class Cleanup { RUN, SKIP }

    private val guard = Any()

    /** Written under [guard]; observable for waiting. */
    private val state = MutableStateFlow<State>(State.Serving)

    /** Running leases by id, with what they do; guarded by [guard]. */
    private val leases = mutableMapOf<Long, String>()
    private var nextLease = 0L

    /** Lease count, observable for draining. */
    private val leaseCount = MutableStateFlow(0)

    private val exitHooks = mutableListOf<Pair<String, suspend () -> Unit>>()
    private val handoverHooks = mutableListOf<HandoverHooks>()

    class HandoverHooks(val prepare: suspend () -> Unit, val recover: suspend () -> Unit)

    /** Runs before the process exits, in registration order; a failure is logged and skipped. */
    fun onExit(name: String, hook: suspend () -> Unit) {
        synchronized(guard) { exitHooks += name to hook }
    }

    /** [HandoverHooks.prepare] runs before another release starts; [HandoverHooks.recover] if it did not. */
    fun onHandover(hooks: HandoverHooks) {
        synchronized(guard) { handoverHooks += hooks }
    }

    fun start(onAttach: () -> Unit) {
        lock.serve(onYield = ::yieldToNewInstance, onAttach = onAttach)
    }

    /** Runs [block] as device-changing work that an exclusive operation waits for. */
    suspend fun <T> lease(operation: String, block: suspend () -> T): T {
        val id = synchronized(guard) {
            when (val current = state.value) {
                State.Serving -> Unit
                is State.Draining -> throw busy(current.operation)
                is State.Exclusive -> throw busy(current.operation)
                State.Exiting, State.Terminating -> throw exiting()
            }
            val id = nextLease++
            leases[id] = operation
            leaseCount.value = leases.size
            id
        }
        try {
            return block()
        } finally {
            synchronized(guard) {
                leases.remove(id)
                leaseCount.value = leases.size
            }
        }
    }

    /**
     * Takes the instance exclusively for [operation], waiting at most [drainMs] for running leases.
     * Throws UNAVAILABLE, naming what runs, when another exclusive operation holds the instance or
     * the leases did not finish in time; nothing was done then.
     */
    suspend fun exclusive(operation: String, drainMs: Long): Exclusive {
        synchronized(guard) {
            when (val current = state.value) {
                State.Serving -> state.value = State.Draining(operation)
                is State.Draining -> throw busy(current.operation)
                is State.Exclusive -> throw busy(current.operation)
                State.Exiting, State.Terminating -> throw exiting()
            }
        }
        val drained = withTimeoutOrNull(drainMs) { leaseCount.first { it == 0 } } != null
        synchronized(guard) {
            // An exit decided while draining wins over the operation.
            if (state.value.isExiting()) throw exiting()
            if (!drained) {
                val running = leases.values.distinct().joinToString()
                state.value = State.Serving
                throw RpcException(ErrorCode.UNAVAILABLE, "teksystemd is busy: $running; $operation did not start")
            }
            state.value = State.Exclusive(operation)
        }
        Log.i(TAG, "$operation holds the instance")
        return Exclusive(operation)
    }

    /** Like [exclusive], but first waits up to [waitMs] for another exclusive holder to finish. */
    suspend fun exclusiveWhenFree(operation: String, waitMs: Long): Exclusive {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            withTimeoutOrNull(maxOf(remaining, 0)) { state.first { it == State.Serving || it.isExiting() } }
            try {
                return exclusive(operation, maxOf(deadline - System.currentTimeMillis(), 0))
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.UNAVAILABLE || System.currentTimeMillis() >= deadline) throw failure
            }
        }
    }

    /**
     * A new deployment asked this instance to yield. Running work gets [YIELD_DRAIN_MS] to finish;
     * after that the instance exits anyway, because a deployment must not wait on a stuck instance.
     * An exclusive operation that is still running then owns the device state it is changing, so the
     * exit hooks, which would run concurrently with it, are skipped; the operation's own recovery
     * (update.json, a rerun of the deployment) covers the interrupted work. Leases serialize with
     * the hooks on the mutexes of the components they touch.
     */
    private fun yieldToNewInstance() {
        if (state.value.isExiting()) return
        scope.launch(Dispatchers.IO) {
            var cleanup = Cleanup.RUN
            val exclusive = try {
                exclusiveWhenFree("yielding to a new deployment", yieldDrainMs)
            } catch (failure: RpcException) {
                Log.w(TAG, "exiting for a new deployment while busy: ${failure.describe()}")
                if (state.value is State.Draining || state.value is State.Exclusive) cleanup = Cleanup.SKIP
                null
            }
            if (exclusive != null) exclusive.exitNow(0) else terminate(0, cleanup)
        }
    }

    private fun busy(operation: String) =
        RpcException(ErrorCode.UNAVAILABLE, "teksystemd is busy: $operation")

    private fun exiting() = RpcException(ErrorCode.UNAVAILABLE, "teksystemd is exiting")

    /**
     * The only exit. The first caller runs the hooks and exits the process; any later caller waits
     * for that to happen instead of running them again. A hook failing, whatever it throws, skips
     * only that hook.
     */
    private suspend fun terminate(code: Int, cleanup: Cleanup = Cleanup.RUN): Nothing {
        val hooks = synchronized(guard) {
            if (state.value == State.Terminating) return@synchronized null
            state.value = State.Terminating
            exitHooks.toList()
        }
        if (hooks == null) awaitCancellation()
        if (cleanup == Cleanup.RUN) {
            withContext(NonCancellable + Dispatchers.IO) {
                for ((name, hook) in hooks) {
                    try {
                        withTimeoutOrNull(EXIT_HOOK_TIMEOUT_MS) { hook() }
                            ?: Log.w(TAG, "exit hook $name did not finish in time")
                    } catch (failure: Throwable) {
                        Log.w(TAG, "exit hook $name failed: ${failure.describe()}", failure)
                    }
                }
            }
        }
        Log.i(TAG, "exiting with code $code")
        exit(code)
    }

    /** The instance taken by [exclusive]; exactly one of its terminal calls ends it. */
    inner class Exclusive internal constructor(val operation: String) {
        /** Returns the instance to serving. */
        fun release() {
            synchronized(guard) {
                val current = state.value
                if (current !is State.Exclusive || current.operation != operation) return
                state.value = State.Serving
            }
            Log.i(TAG, "$operation released the instance")
        }

        /** Exits now, after the exit hooks. */
        suspend fun exitNow(code: Int): Nothing = terminate(code)

        /**
         * Refuses new work at once and exits after the binder reply of the current call had time to
         * reach the App; [finish] runs before the exit hooks.
         */
        fun exitAfterReply(finish: suspend () -> Unit = {}) {
            synchronized(guard) { if (state.value is State.Exclusive) state.value = State.Exiting }
            scope.launch(Dispatchers.IO) {
                delay(REPLY_GRACE_MS)
                try {
                    finish()
                } catch (failure: Throwable) {
                    Log.e(TAG, "$operation could not finish: ${failure.describe()}", failure)
                }
                terminate(0)
            }
        }

        /**
         * Hands the instance to the release [start] launches. The lock is released first so the
         * new instance can take it; the handover counts once another process has held the lock for
         * [HANDOVER_SETTLE_MS], and this process then exits. Otherwise this process takes the lock
         * back and returns why, still holding the instance; it exits instead when some other
         * instance took the lock meanwhile.
         */
        suspend fun handOver(start: () -> Unit): String {
            val hooks = synchronized(guard) { handoverHooks.toList() }
            hooks.forEach { it.prepare() }
            lock.release()
            val failure = try {
                start()
                awaitSuccessor()
            } catch (failure: RpcException) {
                failure.describe()
            }
            if (failure == null) {
                Log.i(TAG, "$operation: the next instance holds the lock; exiting")
                terminate(0)
            }
            Log.e(TAG, "$operation: handover failed: $failure")
            if (!lock.reacquire(REACQUIRE_TIMEOUT_MS)) {
                Log.w(TAG, "another instance took the lock during the handover; exiting")
                terminate(0)
            }
            hooks.forEach { it.recover() }
            return failure
        }

        /** Null once another process took the lock and kept it; otherwise why not. */
        private suspend fun awaitSuccessor(): String? {
            val deadline = System.currentTimeMillis() + HANDOVER_TIMEOUT_MS
            while (!lock.isHeldElsewhere()) {
                if (System.currentTimeMillis() >= deadline) {
                    return "the next release did not take the instance lock within ${HANDOVER_TIMEOUT_MS / 1000}s"
                }
                delay(PROBE_MS)
            }
            val settled = System.currentTimeMillis() + HANDOVER_SETTLE_MS
            while (System.currentTimeMillis() < settled) {
                delay(PROBE_MS)
                if (!lock.isHeldElsewhere()) return "the next release exited right after it started"
            }
            return null
        }
    }

    companion object {
        private const val TAG = "teksystemd-lifecycle"

        /** Lets the binder reply reach the App before the process goes away. */
        const val REPLY_GRACE_MS = 1_000L

        /** How long a new deployment lets running work finish; [SystemdLock] waits longer. */
        const val YIELD_DRAIN_MS = 30_000L

        /** How long App-requested exclusive operations wait for running leases. */
        const val USER_DRAIN_MS = 5_000L

        private const val EXIT_HOOK_TIMEOUT_MS = 10_000L
        private const val HANDOVER_TIMEOUT_MS = 20_000L
        private const val HANDOVER_SETTLE_MS = 3_000L
        private const val PROBE_MS = 250L
        private const val REACQUIRE_TIMEOUT_MS = 5_000L
    }
}
