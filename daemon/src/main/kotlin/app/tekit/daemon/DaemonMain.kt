package app.tekit.daemon

import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlin.system.exitProcess

/**
 * The `app_process` entrypoint. `boot` is the first activation after installation, `daemon` a later
 * one (including the process the restart path spawns); both build the same runtime and run the same
 * idempotent startup. The class name is wire-visible because the App's activation command starts
 * `app.tekit.daemon.DaemonMain`.
 */
object DaemonMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        val entrypoint = parseEntrypoint(args)
        if (entrypoint == null) {
            Log.e(TAG, "invalid tekit-daemon arguments: ${args.joinToString(" ")}")
            exitProcess(1)
        }
        val mode = entrypoint.mode
        try {
            Os.setsid()
        } catch (failure: ErrnoException) {
            Log.w(TAG, "could not start a new session: ${failure.describe()}")
        }
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        setProcessName(Endpoints.DAEMON_NICE_NAME)
        val runtime = DaemonRuntime()
        try {
            if (!runtime.start(mode, entrypoint.userId)) {
                exitProcess(0)
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "tekit-daemon failed to start: ${failure.describe()}", failure)
            exitProcess(1)
        }
        Looper.loop()
    }

    /**
     * Parses `boot|daemon [userId]`. The user argument is optional so commands written for the
     * single-user daemon keep starting user 0; a new activation command always passes the target.
     */
    internal fun parseEntrypoint(args: Array<String>): DaemonEntrypoint? {
        if (args.size > 2) {
            return null
        }
        val mode = when (args.getOrNull(0)) {
            null, "daemon" -> StartMode.DAEMON
            "boot" -> StartMode.BOOT
            else -> return null
        }
        val userText = args.getOrNull(1)
        val userId = if (userText == null) {
            Endpoints.USER_ID
        } else {
            userText.toIntOrNull()?.takeIf { it in 0..Endpoints.MAX_USER_ID } ?: return null
        }
        return DaemonEntrypoint(mode, userId)
    }

    private fun setProcessName(name: String) {
        try {
            Class.forName("android.os.Process")
                .getMethod("setArgV0", String::class.java)
                .invoke(null, name)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not set the process name to $name: ${failure.describe()}")
        } catch (failure: LinkageError) {
            Log.w(TAG, "could not set the process name to $name: ${failure.describe()}")
        }
    }

    private const val TAG = "tekit-daemon"
}

internal data class DaemonEntrypoint(val mode: StartMode, val userId: Int)
