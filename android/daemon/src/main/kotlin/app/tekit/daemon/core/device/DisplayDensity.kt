package app.tekit.daemon.core.device

import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import android.view.Display
import android.view.IWindowManager
import app.tekit.protocol.DisplayBaseline
import app.tekit.protocol.DisplayTrial
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The default display's density override, driven the way `wm density` does it. A new density is a
 * trial: it is undone here after [DisplayTrial.TIMEOUT_MS] unless the App confirms it, so an
 * unusable density never depends on the App to recover. The window manager persists the override.
 */
internal class DisplayDensity(private val scope: CoroutineScope) {
    private sealed interface State {
        data object Stable : State
        class Trial(val restore: Int, val timer: Job) : State
    }

    private val mutex = Mutex()
    private var state: State = State.Stable

    /** The density `wm density reset` left, measured by this process. */
    private var measured: Int? = null

    /** Resets the density, records what the device falls back to, and puts the override back. */
    suspend fun measure() = mutex.withLock { measureLocked() }

    /** The last measurement; without one, [measure] decides between measuring now and NOT_FOUND. */
    suspend fun baseline(measure: Boolean): DisplayBaseline = mutex.withLock {
        if (measured == null && measure) measureLocked()
        DisplayBaseline(
            measured ?: throw RpcException(ErrorCode.NOT_FOUND, "this process has not measured the display density"),
        )
    }

    /** Applies [density] until it is confirmed; a running trial is replaced and keeps its way back. */
    suspend fun attempt(density: Int) = mutex.withLock {
        if (density !in SUPPORTED) {
            throw RpcException(ErrorCode.BAD_REQUEST, "density $density is outside $SUPPORTED")
        }
        val restore = when (val current = state) {
            State.Stable -> call { getBaseDisplayDensity(Display.DEFAULT_DISPLAY) }
            is State.Trial -> {
                current.timer.cancel()
                current.restore
            }
        }
        try {
            apply(density)
        } finally {
            // Armed even when the call failed: a change whose outcome is unknown is undone too.
            val timer = scope.launch(Dispatchers.IO) {
                delay(DisplayTrial.TIMEOUT_MS)
                expire()
            }
            state = State.Trial(restore, timer)
        }
    }

    suspend fun confirm() = mutex.withLock {
        val trial = state as? State.Trial
            ?: throw RpcException(ErrorCode.NOT_FOUND, "there is no density trial to confirm")
        trial.timer.cancel()
        state = State.Stable
    }

    /** Idempotent: without a trial the density is already back. */
    suspend fun cancel() = mutex.withLock {
        val trial = state as? State.Trial ?: return@withLock
        apply(trial.restore)
        trial.timer.cancel()
        state = State.Stable
    }

    /** Drops any trial and the override, leaving the device's own density. */
    suspend fun reset() = mutex.withLock {
        (state as? State.Trial)?.timer?.cancel()
        state = State.Stable
        call { clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, Endpoints.USER_ID) }
    }

    private suspend fun expire() = mutex.withLock {
        val trial = state as? State.Trial ?: return@withLock
        try {
            apply(trial.restore)
            Log.i(TAG, "density trial expired; restored ${trial.restore}")
        } catch (failure: RpcException) {
            Log.e(TAG, "could not restore density ${trial.restore}: ${failure.describe()}", failure)
        }
        state = State.Stable
    }

    private fun measureLocked() {
        val before = call { getBaseDisplayDensity(Display.DEFAULT_DISPLAY) }
        call { clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, Endpoints.USER_ID) }
        val baseline = call { getBaseDisplayDensity(Display.DEFAULT_DISPLAY) }
        if (before != baseline) apply(before)
        measured = baseline
        Log.i(TAG, "baseline density $baseline, current $before")
    }

    /** The device's own density is expressed as no override. */
    private fun apply(density: Int) = call {
        if (density == getInitialDisplayDensity(Display.DEFAULT_DISPLAY)) {
            clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, Endpoints.USER_ID)
        } else {
            setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, Endpoints.USER_ID)
        }
    }

    private inline fun <T> call(block: IWindowManager.() -> T): T {
        val manager = IWindowManager.Stub.asInterface(ServiceManager.getService("window"))
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the window manager is unavailable")
        return try {
            manager.block()
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "the window manager call failed: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "the window manager refused: ${failure.describe()}", failure)
        }
    }

    private companion object {
        const val TAG = "teksystemd-display"

        /** 72 is the lowest density `wm density` accepts; 1000 is far above any tablet panel. */
        val SUPPORTED = 72..1000
    }
}
