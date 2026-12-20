package app.tekit.daemon.system

import android.util.Log
import android.view.IWindowManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The default display's density override, driven the way `wm density` does it.
 *
 * A change made by [tryDensity] is a trial: the class owns a ten-second timer that restores the
 * previous density unless [confirm] is called. [cancel] and [close] restore immediately. The class
 * is the owner of its timer, so no external scope can drop the rollback.
 */
internal class DisplayDensity(
    private val display: DisplayDensityAccess,
) : AutoCloseable, DisplayControl {
    constructor(windowManager: () -> IWindowManager?, userId: Int) :
        this(WindowManagerDisplayDensity(windowManager, userId))

    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tekit-daemon-display").apply { isDaemon = true }
    }

    private class Trial(val restore: Int) {
        var timer: ScheduledFuture<*>? = null
    }

    private var trial: Trial? = null
    private var closed = false

    /** Prefers the panel's initial density, followed by the trial's restore density or base density. */
    override fun baseline(): Int {
        synchronized(lock) {
            checkOpen()
            return initialDensity() ?: trial?.restore ?: currentDensity()
        }
    }

    /**
     * Applies [density] and returns the density to restore. If a trial is already open, its
     * original restore value is kept and returned, so repeated attempts cannot stack.
     */
    override fun tryDensity(density: Int): Int {
        synchronized(lock) {
            checkOpen()
            requirePositiveDensity(density)
            val open = trial
            val next = Trial(open?.restore ?: currentDensity())
            apply(density)
            next.timer = scheduler.schedule(
                { revert(next) },
                TRIAL_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
            open?.timer?.cancel(false)
            trial = next
            return next.restore
        }
    }

    /** Keeps the current density and drops the rollback timer. Idempotent. */
    override fun confirm() {
        synchronized(lock) {
            val open = trial ?: return
            open.timer?.cancel(false)
            trial = null
        }
    }

    /** Restores the density from before the trial. Idempotent. */
    override fun cancel() {
        synchronized(lock) {
            val open = trial ?: return
            apply(open.restore)
            open.timer?.cancel(false)
            trial = null
        }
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
                trial = null
                Log.i(TAG, "density trial expired; restored ${expected.restore}")
            } catch (failure: RpcException) {
                Log.e(TAG, "could not restore density ${expected.restore}: ${failure.describe()}", failure)
            }
        }
    }

    private fun currentDensity(): Int {
        val density = display.readBaseDensity()
        if (density <= 0) {
            throw RpcException(ErrorCode.UNAVAILABLE, "window manager reported density $density")
        }
        return density
    }

    private fun initialDensity(): Int? {
        return try {
            display.readInitialDensity().takeIf { it > 0 }
        } catch (_: RpcException) {
            // Some OEM window managers do not expose the initial density.
            null
        }
    }

    /** The device's own density is expressed as no override. */
    private fun apply(density: Int) {
        if (density == initialDensity()) {
            display.clearForcedDensity()
        } else {
            display.setForcedDensity(density)
        }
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

/**
 * The one density rule shared by a trial and its handler: only a positive dpi value is a density the
 * window manager may be asked to apply.
 */
internal fun requirePositiveDensity(density: Int) {
    if (density <= 0) {
        throw RpcException(ErrorCode.BAD_REQUEST, "density $density is not positive")
    }
}
