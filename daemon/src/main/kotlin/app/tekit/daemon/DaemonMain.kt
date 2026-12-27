package app.tekit.daemon

import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlin.system.exitProcess

/**
 * The `app_process` entrypoint. `boot` is App activation or the installer replacement, `daemon` is
 * the self-update/restart replacement, and `hydrate --companion-user <id>` is Companion's manual
 * recovery entry. `--replace` alone makes a new process take the instance from a live holder; the
 * other starts reattach or forward hydrate. The class name is wire-visible because the App's
 * activation command starts `app.tekit.daemon.DaemonMain`.
 */
object DaemonMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        val entry = parseEntry(args)
        if (entry == null) {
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
            if (!runtime.start(entry.mode, entry.companionUserId, entry.replace)) {
                exitProcess(0)
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "tekit-daemon failed to start: ${failure.describe()}", failure)
            exitProcess(1)
        }
        Looper.loop()
    }

    private data class Entry(
        val mode: StartMode,
        val companionUserId: Int? = null,
        val replace: Boolean = false,
    )

    private fun parseEntry(args: Array<String>): Entry? {
        val mode = when (val entrypoint = args.firstOrNull()) {
            null, "daemon" -> StartMode.DAEMON
            "boot" -> StartMode.BOOT
            "hydrate" -> StartMode.HYDRATE
            else -> {
                Log.e(TAG, "unknown tekit-daemon entrypoint: $entrypoint")
                return null
            }
        }
        var companionUserId: Int? = null
        var replace = false
        var index = 1
        while (index < args.size) {
            when (val option = args[index]) {
                "--replace" -> replace = true
                "--companion-user" -> {
                    companionUserId = args.getOrNull(index + 1)?.toIntOrNull()?.takeIf { it > 0 }
                    if (companionUserId == null) {
                        Log.e(TAG, "$option requires a positive user id")
                        return null
                    }
                    index += 1
                }
                else -> {
                    Log.e(TAG, "unknown tekit-daemon option: $option")
                    return null
                }
            }
            index += 1
        }
        if (mode == StartMode.HYDRATE && companionUserId == null) {
            Log.e(TAG, "hydrate requires --companion-user <id>")
            return null
        }
        return Entry(mode, companionUserId.takeIf { mode == StartMode.HYDRATE }, replace)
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
