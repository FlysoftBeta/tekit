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
 * one (including the process the restart path spawns), and `hydrate` the boot/adb-side hydration
 * entry after package bring-up. All build the same runtime; `hydrate` joins a running holder by
 * forwarding the hydrate request and otherwise becomes the daemon and starts hydration. The class
 * name is wire-visible because the App's activation command starts
 * `app.tekit.daemon.DaemonMain`.
 */
object DaemonMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        val mode = parseMode(args)
        if (mode == null) {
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
            if (!runtime.start(mode)) {
                exitProcess(0)
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "tekit-daemon failed to start: ${failure.describe()}", failure)
            exitProcess(1)
        }
        Looper.loop()
    }

    private fun parseMode(args: Array<String>): StartMode? =
        when (val entrypoint = args.firstOrNull()) {
            null, "daemon" -> StartMode.DAEMON
            "boot" -> StartMode.BOOT
            "hydrate" -> StartMode.HYDRATE
            else -> {
                Log.e(TAG, "unknown tekit-daemon entrypoint: $entrypoint")
                null
            }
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
