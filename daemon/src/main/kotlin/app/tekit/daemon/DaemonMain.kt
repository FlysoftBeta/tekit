package app.tekit.daemon

import android.os.Looper
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlin.system.exitProcess

/**
 * The `app_process` entrypoint. The `boot` and `daemon` commands start the runtime for a managed
 * profile. The class name is wire-visible because the App's activation command starts
 * `app.tekit.daemon.DaemonMain`.
 */
object DaemonMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        val uid = Process.myUid()
        if (uid != Endpoints.SYSTEM_UID) {
            Log.e(TAG, "tekit-daemon requires system UID ${Endpoints.SYSTEM_UID}, got $uid")
            exitProcess(1)
        }
        val targetUserId = parseTargetUserId(args)
        if (targetUserId == null) {
            Log.e(TAG, "invalid tekit-daemon arguments: ${args.joinToString(" ")}")
            exitProcess(1)
        }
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
            runtime.start(targetUserId)
        } catch (failure: Throwable) {
            Log.e(TAG, "tekit-daemon failed to start: ${failure.describe()}", failure)
            exitProcess(1)
        }
        Looper.loop()
    }

    /**
     * Reads the managed profile user id from `boot <userId>` or `daemon <userId>`.
     */
    internal fun parseTargetUserId(args: Array<String>): Int? {
        if (args.size != 2 || (args[0] != "boot" && args[0] != "daemon")) {
            return null
        }
        return Endpoints.parseManagedProfileUserId(args[1])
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
