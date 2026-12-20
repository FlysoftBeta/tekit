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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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

        data class Exclusive(val operation: String) : Phase

        data object Stopping : Phase
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var phase: Phase = Phase.Starting
    private val exitHooks = mutableListOf<Pair<String, () -> Unit>>()
    private val finishing = AtomicBoolean(false)

    val state: DaemonState
        get() = lock.withLock { phase.toState() }

    /** Registers an instance cleanup hook that runs before the process exits. */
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
                    Phase.Serving -> {
                        phase = Phase.Exclusive(operation)
                        logger.info("$operation holds the instance")
                        return Exclusive(operation)
                    }
                    is Phase.Exclusive -> {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0L) {
                            throw RpcException(
                                ErrorCode.UNAVAILABLE,
                                "tekit-daemon is busy: ${current.operation}",
                            )
                        }
                        try {
                            changed.awaitNanos(remaining)
                        } catch (failure: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw RpcException(
                                ErrorCode.UNAVAILABLE,
                                "interrupted while waiting for ${current.operation}",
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

    /**
     * Stops the instance immediately for a yield without a pending restart. Cleanup runs once
     * even if a delayed stop has been scheduled.
     */
    fun stop() {
        beginStopping()
        finishStop()
    }

    /**
     * Closes the exclusive gate immediately and schedules cleanup in the instance [scope] after
     * the reply grace period. Repeated requests share the first schedule.
     */
    fun stopAfterReply(scope: CoroutineScope, graceMs: Long) {
        if (beginStopping()) {
            scope.launch {
                delay(graceMs)
                finishStop()
            }
        }
    }

    /** Gives the reply time to leave, then shuts down after a successful restart handoff. */
    fun restartAfterReply(scope: CoroutineScope, graceMs: Long, restart: () -> Boolean) {
        scope.launch {
            delay(graceMs)
            if (state != DaemonState.STOPPING && restart()) {
                stopAfterReply(scope, graceMs)
            }
        }
    }

    private fun beginStopping(): Boolean {
        lock.withLock {
            if (phase == Phase.Stopping) {
                return false
            }
            phase = Phase.Stopping
            changed.signalAll()
        }
        logger.info("stopping tekit-daemon")
        return true
    }

    /** Runs every hook once, with its own [hookTimeoutMs] deadline, and exits with code 0. */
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

        override fun close() {
            if (!released.compareAndSet(false, true)) {
                return
            }
            lock.withLock {
                val current = phase
                if (current is Phase.Exclusive && current.operation == operation) {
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
