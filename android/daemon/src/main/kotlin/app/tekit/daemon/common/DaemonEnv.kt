package app.tekit.daemon.common

import android.util.Log
import java.io.File

/** Facts about the current daemon process, shared by every role. */
object DaemonEnv {
    private const val TAG = "teksystemd"

    val pid: Int
        get() = android.system.Os.getpid()

    val uid: Int
        get() = android.system.Os.getuid()

    /** Kernel process name (`prctl`/`--nice-name`); used to verify the peer. */
    val processName: String
        get() = try {
            File("/proc/self/comm").readText().trim()
        } catch (failure: java.io.IOException) {
            ""
        }

    /**
     * Sets both argv0 and the kernel comm. app_process only honors `--nice-name` after the JVM
     * starts, so long-lived daemons set their own name once so the peer check and `pidof` agree.
     */
    fun setProcessName(name: String) {
        try {
            Class.forName("android.os.Process")
                .getMethod("setArgV0", String::class.java)
                .invoke(null, name)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not set the process name to $name", failure)
        }
    }
}
