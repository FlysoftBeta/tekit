package app.tekit.daemon

import android.util.Log
import app.tekit.protocol.DaemonState
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.system.exitProcess

/** Where lifecycle diagnostics go; a test substitutes a recorder instead of Android's log. */
internal interface LifecycleLogger {
    fun info(message: String)

    fun warn(message: String, failure: Throwable? = null)

    fun error(message: String, failure: Throwable? = null)
}

private object AndroidLifecycleLogger : LifecycleLogger {
    override fun info(message: String) {
        Log.i(TAG, message)
    }

    override fun warn(message: String, failure: Throwable?) {
        if (failure == null) Log.w(TAG, message) else Log.w(TAG, message, failure)
    }

    override fun error(message: String, failure: Throwable?) {
        if (failure == null) Log.e(TAG, message) else Log.e(TAG, message, failure)
    }
}

/**
 * The life of this instance and the only place it ends.
 *
 * [DaemonState] has exactly one owner here: [startServing] moves `STARTING` to `SERVING`, [exclusive]
 * moves it to `EXCLUSIVE` until [Exclusive.close], and [beginStopping] moves it to `STOPPING` once;
 * [finishStop] then runs the exit hooks and exits. A stop that races an exclusive operation wins;
 * the operation must not write after its owner observes `STOPPING`. There is no lease machinery:
 * only an exclusive holder blocks another exclusive operation, and only for the caller's timeout.
 */
internal class Lifecycle(
    private val exit: (Int) -> Nothing = { code -> exitProcess(code) },
    private val logger: LifecycleLogger = AndroidLifecycleLogger,
    private val hookTimeoutMs: Long = EXIT_HOOK_TIMEOUT_MS,
) {
    private sealed interface Phase {
        data object Starting : Phase

        data object Serving : Phase

        data class Exclusive(val permit: Lifecycle.Exclusive) : Phase

        data object Stopping : Phase
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var phase: Phase = Phase.Starting
    private val exitHooks = mutableListOf<Pair<String, () -> Unit>>()
    private val finishing = AtomicBoolean(false)

    val state: DaemonState
        get() = lock.withLock { phase.toState() }

    /** Registers a cleanup hook that runs in [stop] before the process exits. */
    fun onExit(name: String, hook: () -> Unit) {
        lock.withLock {
            if (phase == Phase.Stopping) {
                logger.warn("exit hook $name was registered after shutdown started and will not run")
                return
            }
            exitHooks += name to hook
        }
    }

    /** Moves a fresh instance into service. Calling it again while serving is a no-op. */
    fun startServing() {
        lock.withLock {
            when (phase) {
                Phase.Starting -> {
                    phase = Phase.Serving
                    changed.signalAll()
                    logger.info("tekit-daemon is serving")
                }
                Phase.Serving -> Unit
                is Phase.Exclusive, Phase.Stopping -> throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "tekit-daemon cannot start serving from ${phase.toState()}",
                )
            }
        }
    }

    /**
     * Takes the instance exclusively for [operation], waiting up to [timeoutMs] for a running
     * exclusive operation to close. A timeout or a non-serving state is UNAVAILABLE and changed
     * nothing.
     */
    fun exclusive(operation: String, timeoutMs: Long): Exclusive {
        if (operation.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the exclusive operation is blank")
        }
        if (timeoutMs < 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the exclusive timeout $timeoutMs is negative")
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                when (val current = phase) {
                    Phase.Starting -> throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        "tekit-daemon is still starting",
                    )
                    Phase.Serving -> return claimExclusiveLocked(operation)
                    is Phase.Exclusive -> {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0L) {
                            throw RpcException(
                                ErrorCode.UNAVAILABLE,
                                "tekit-daemon is busy: ${current.permit.operation}",
                            )
                        }
                        try {
                            changed.awaitNanos(remaining)
                        } catch (failure: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw RpcException(
                                ErrorCode.UNAVAILABLE,
                                "interrupted while waiting for ${current.permit.operation}",
                            )
                        }
                    }
                    Phase.Stopping -> throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        "tekit-daemon is stopping",
                    )
                }
            }
        }
    }

    /** Periodic writers take the same gate as RPCs and retry on a later tick when busy. */
    fun tryExclusive(operation: String): Exclusive? = lock.withLock {
        if (phase == Phase.Serving) claimExclusiveLocked(operation) else null
    }

    private fun claimExclusiveLocked(operation: String): Exclusive {
        val permit = Exclusive(operation)
        phase = Phase.Exclusive(permit)
        logger.info("$operation holds the instance")
        return permit
    }

    /**
     * The only normal exit. The first caller stops the instance, runs every hook (each bounded by
     * [hookTimeoutMs] and isolated from the others), then exits with code 0. Later callers return
     * without running anything again.
     */
    fun stop() {
        beginStopping()
        finishStop()
    }

    /**
     * Moves the instance to [DaemonState.STOPPING] without exiting, so the reply that is being
     * built can still leave the process. New exclusive operations are refused from now on; a
     * holder's [Exclusive.close] cannot move the instance back to serving.
     */
    fun beginStopping() {
        lock.withLock {
            if (phase == Phase.Stopping) {
                return
            }
            phase = Phase.Stopping
            changed.signalAll()
        }
        logger.info("stopping tekit-daemon")
    }

    /** Runs the exit hooks once after [beginStopping] and exits with code 0. */
    private fun finishStop() {
        if (!finishing.compareAndSet(false, true)) {
            return
        }
        val hooks = lock.withLock { exitHooks.toList() }
        hooks.forEach { (name, hook) -> runHook(name, hook) }
        logger.info("tekit-daemon exited")
        exit(0)
    }

    private fun runHook(name: String, hook: () -> Unit) {
        val worker = thread(start = true, isDaemon = true, name = "tekit-daemon-exit") {
            try {
                hook()
            } catch (failure: Throwable) {
                logger.error("exit hook $name failed", failure)
            }
        }
        try {
            worker.join(maxOf(hookTimeoutMs, 1L))
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.warn("interrupted while waiting for exit hook $name")
        }
        if (worker.isAlive) {
            logger.warn("exit hook $name did not finish within ${hookTimeoutMs}ms")
            worker.interrupt()
        }
    }

    /** The instance taken by [exclusive]; [close] returns it to [DaemonState.SERVING]. */
    inner class Exclusive internal constructor(val operation: String) : AutoCloseable {
        private val released = AtomicBoolean(false)

        fun requireActive() = lock.withLock {
            if (released.get() || (phase as? Phase.Exclusive)?.permit !== this) {
                throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon no longer authorizes $operation")
            }
        }

        override fun close() {
            if (!released.compareAndSet(false, true)) {
                return
            }
            lock.withLock {
                val current = phase
                if (current is Phase.Exclusive && current.permit === this) {
                    phase = Phase.Serving
                    changed.signalAll()
                    logger.info("$operation released the instance")
                }
            }
        }
    }

    private fun Phase.toState(): DaemonState = when (this) {
        Phase.Starting -> DaemonState.STARTING
        Phase.Serving -> DaemonState.SERVING
        is Phase.Exclusive -> DaemonState.EXCLUSIVE
        Phase.Stopping -> DaemonState.STOPPING
    }

}

private const val TAG = "tekit-daemon-lifecycle"
private const val EXIT_HOOK_TIMEOUT_MS = 10_000L
