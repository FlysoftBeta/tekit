package app.tekit.daemon.core

import android.os.ServiceManager
import android.util.Log
import android.view.IWindowManager

/**
 * A density trial is reverted unless confirmed within ten seconds. The override lives in the window
 * manager, so the daemon owns the timer rather than the UI.
 */
internal class DisplayDensity {
    private var original = UNKNOWN
    private var timer: Thread? = null

    @Synchronized
    fun baseline(): Int = windowManager().getBaseDisplayDensity(DISPLAY_ID)

    @Synchronized
    fun tryDensity(density: Int): Int {
        val manager = windowManager()
        if (original == UNKNOWN) original = manager.getBaseDisplayDensity(DISPLAY_ID)
        manager.setForcedDisplayDensityForUser(DISPLAY_ID, density, USER_ID)
        scheduleRevert(manager)
        return original
    }

    @Synchronized
    fun confirm(): Int {
        stopTimer()
        return original.also { original = UNKNOWN }
    }

    @Synchronized
    fun cancel() {
        stopTimer()
        if (original != UNKNOWN) {
            try {
                windowManager().clearForcedDisplayDensityForUser(DISPLAY_ID, USER_ID)
            } catch (failure: Exception) {
                Log.w(TAG, "could not restore the display density", failure)
            }
            original = UNKNOWN
        }
    }

    private fun scheduleRevert(manager: IWindowManager) {
        stopTimer()
        val density = original
        timer = Thread({
            try {
                Thread.sleep(TRIAL_MS)
            } catch (failure: InterruptedException) {
                return@Thread
            }
            synchronized(this) {
                if (original == density) {
                    try {
                        manager.clearForcedDisplayDensityForUser(DISPLAY_ID, USER_ID)
                    } catch (failure: Exception) {
                        Log.w(TAG, "could not revert the display density", failure)
                    }
                    original = UNKNOWN
                    timer = null
                }
            }
        }, "display-revert").also { it.start() }
    }

    private fun stopTimer() {
        timer?.interrupt()
        timer = null
    }

    private fun windowManager(): IWindowManager =
        IWindowManager.Stub.asInterface(ServiceManager.getService("window"))
            ?: throw IllegalStateException("window manager is unavailable")

    private companion object {
        const val TAG = "tekit-daemon-display"
        const val DISPLAY_ID = 0
        const val USER_ID = 0
        const val UNKNOWN = -1
        const val TRIAL_MS = 10_000L
    }
}
