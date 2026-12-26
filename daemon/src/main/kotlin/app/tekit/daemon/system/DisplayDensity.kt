package app.tekit.daemon.system

import android.os.RemoteException
import android.util.Log
import android.view.Display
import android.view.IWindowManager
import app.tekit.protocol.DisplayRecoveryPlan
import app.tekit.protocol.DisplayRecoveryResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The default display's density override, driven the way `wm density` does it.
 *
 * The window manager binder is supplied by the attached App: the daemon's vendor domain cannot look
 * up `window_service`, so it uses the same bridge-binder pattern as the package services.
 *
 * A change made by [tryDensity] is a trial: the class owns a ten-second timer that restores the
 * previous density unless [confirm] is called. [cancel] and [close] restore immediately. The class
 * is the owner of its timer, so no external scope can drop the rollback.
 */
internal class DisplayDensity(
    private val readInitialDensity: () -> Int,
    private val readCurrentDensity: () -> Int,
    private val writeDensity: (density: Int, clearOverride: Boolean) -> Unit,
) : AutoCloseable {
    constructor(windowManager: () -> IWindowManager?) : this(
        readInitialDensity = { call(windowManager) { getInitialDisplayDensity(Display.DEFAULT_DISPLAY) } },
        readCurrentDensity = { call(windowManager) { getBaseDisplayDensity(Display.DEFAULT_DISPLAY) } },
        writeDensity = { density, clearOverride ->
            call(windowManager) {
                if (clearOverride) {
                    clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, Endpoints.USER_ID)
                } else {
                    setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, Endpoints.USER_ID)
                }
            }
        },
    )

    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tekit-daemon-display").apply { isDaemon = true }
    }

    private class Trial(val target: Int, val restore: Int) {
        var timer: ScheduledFuture<*>? = null
        val uncertainTargets = mutableSetOf<Int>()

        fun includes(density: Int): Boolean = target == density || density in uncertainTargets
    }

    private var trial: Trial? = null
    private var closed = false

    /** Prefers the panel's initial density, falling back to the current base density. */
    fun baseline(): Int {
        synchronized(lock) {
            checkOpen()
            val initial = try {
                readInitialDensity()
            } catch (failure: RpcException) {
                // Some OEM window managers do not expose the initial density; use the base one.
                null
            }
            if (initial != null && initial > 0) {
                return initial
            }
            return currentDensity()
        }
    }

    /**
     * Applies [density] and returns the density to restore. If a trial is already open, its
     * original restore value is kept and returned, so repeated attempts cannot stack.
     */
    fun tryDensity(density: Int): Int {
        synchronized(lock) {
            checkOpen()
            requirePositiveDensity(density)
            val open = trial
            val next = Trial(density, open?.restore ?: currentDensity())
            // Schedule before writing: a Binder failure can leave the new density in effect.
            next.timer = scheduler.schedule(
                { revert(next) },
                TRIAL_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
            var applied = false
            try {
                apply(density)
                applied = true
                return next.restore
            } finally {
                if (applied || open == null) {
                    open?.timer?.cancel(false)
                    trial = next
                } else {
                    next.timer?.cancel(false)
                    open.uncertainTargets += density
                }
            }
        }
    }

    /** Keeps the current density and drops the rollback timer. Idempotent. */
    fun confirm() {
        synchronized(lock) {
            val open = trial ?: return
            finishTrial(open)
        }
    }

    /** Restores the density from before the trial. Idempotent. */
    fun cancel() {
        synchronized(lock) {
            val open = trial ?: return
            apply(open.restore)
            finishTrial(open)
        }
    }

    /** Settles an App recovery record against the actual display and the daemon's open trial. */
    fun recover(plan: DisplayRecoveryPlan): DisplayRecoveryResult = synchronized(lock) {
        checkOpen()
        requirePositiveDensity(plan.trialDensity)
        plan.restoreDensity?.let(::requirePositiveDensity)
        val open = trial
        if (open != null && !open.includes(plan.trialDensity)) {
            throw RpcException(ErrorCode.UNAVAILABLE, "a different density trial is open")
        }
        val current = currentDensity()
        val isTrialDensity = open?.includes(current) ?: (current == plan.trialDensity)
        val restore = (open?.restore ?: plan.restoreDensity).takeIf { isTrialDensity && it != current }
        restore?.let(::apply)
        open?.let(::finishTrial)
        DisplayRecoveryResult(restore ?: current, restored = restore != null)
    }

    private fun finishTrial(open: Trial) {
        open.timer?.cancel(false)
        trial = null
    }

    /**
     * Stops the timer and restores an open trial. A failed restore is reported, because the
     * density would otherwise be left at a value the user did not confirm.
     */
    override fun close() {
        var failure: RpcException? = null
        synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            val open = trial
            if (open != null) {
                open.timer?.cancel(false)
                trial = null
                try {
                    apply(open.restore)
                } catch (error: RpcException) {
                    failure = error
                } catch (error: RuntimeException) {
                    failure = RpcException(
                        ErrorCode.INTERNAL,
                        "could not restore density ${open.restore}: ${error.describe()}",
                        error,
                    )
                }
            }
        }
        scheduler.shutdownNow()
        failure?.let { throw it }
    }

    private fun revert(expected: Trial) {
        synchronized(lock) {
            if (trial !== expected) {
                return
            }
            try {
                apply(expected.restore)
                finishTrial(expected)
                Log.i(TAG, "density trial expired; restored ${expected.restore}")
            } catch (failure: RpcException) {
                Log.e(TAG, "could not restore density ${expected.restore}: ${failure.describe()}", failure)
            }
        }
    }

    private fun currentDensity(): Int {
        val density = readCurrentDensity()
        if (density <= 0) {
            throw RpcException(ErrorCode.UNAVAILABLE, "window manager reported density $density")
        }
        return density
    }

    /** The device's own density is expressed as no override. */
    private fun apply(density: Int) {
        val initial = try {
            readInitialDensity()
        } catch (failure: RpcException) {
            0
        }
        writeDensity(density, initial > 0 && density == initial)
    }

    private fun checkOpen() {
        if (closed) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the display density owner is closed")
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-display"
        const val TRIAL_TIMEOUT_MS = 10_000L
    }
}

private inline fun <T> call(windowManager: () -> IWindowManager?, block: IWindowManager.() -> T): T {
    val manager = windowManager()
        ?: throw RpcException(
            ErrorCode.UNAVAILABLE,
            "the App is not attached; the window manager is unavailable",
        )
    return try {
        manager.block()
    } catch (failure: RemoteException) {
        throw RpcException(
            ErrorCode.DISCONNECTED,
            "the window manager call failed: ${failure.describe()}",
            failure,
        )
    } catch (failure: SecurityException) {
        throw RpcException(
            ErrorCode.PERMISSION_DENIED,
            "the window manager refused: ${failure.describe()}",
            failure,
        )
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "bad window manager arguments: ${failure.describe()}", failure)
    } catch (failure: LinkageError) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "the window manager binder changed shape: ${failure.describe()}",
            failure,
        )
    } catch (failure: RuntimeException) {
        throw RpcException(ErrorCode.INTERNAL, "the window manager call failed: ${failure.describe()}", failure)
    }
}

/**
 * The one density rule shared by a trial and its handler: only a positive dpi value is a density the
 * window manager may be asked to apply.
 */
internal fun requirePositiveDensity(density: Int) {
    if (density <= 0) {
        throw RpcException(ErrorCode.BAD_REQUEST, "density $density is not positive")
    }
}
