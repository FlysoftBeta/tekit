package app.tekit.adb

import android.os.Looper
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlin.system.exitProcess

private const val TAG = "tekit-adb"

/**
 * `app_process` entrypoint of the shell-side hydrate bring-up (uid 2000).
 *
 * It takes an optional installed `app.tekit` APK path and otherwise resolves it from the package
 * manager. The boot hydrate command supplies the installed APK as `CLASSPATH` and as the argument.
 */
object HydrateMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        setProcessName(Endpoints.BOOTSTRAP_NICE_NAME)
        try {
            HydrateFlow.run(parseApkArgument(args))
        } catch (failure: BootstrapFailure) {
            fail(failure.message ?: "hydrate failed", failure)
        } catch (failure: Throwable) {
            fail(failure.describe(), failure)
        }
        Log.i(TAG, "hydrate bring-up finished")
        exitProcess(0)
    }

    private fun fail(message: String, failure: Throwable): Nothing {
        Log.e(TAG, "hydrate failed: $message", failure)
        System.err.println("$TAG: hydrate failed: $message")
        exitProcess(1)
    }

    /** `HydrateMain [apk]`; an unknown option or a second APK is a clear failure. */
    private fun parseApkArgument(args: Array<String>): String? {
        var apkArgument: String? = null
        for (argument in args) {
            if (argument.startsWith("--")) {
                throw BootstrapFailure("unknown hydrate option: $argument")
            }
            if (apkArgument != null) {
                throw BootstrapFailure("unexpected hydrate argument: $argument")
            }
            apkArgument = argument
        }
        return apkArgument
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
}
