package app.tekit.daemon.common

import app.tekit.protocol.Role
import java.io.File

/** Facts about the current daemon process, shared by every role. */
object DaemonEnv {
    val pid: Int
        get() = android.system.Os.getpid()

    val uid: Int
        get() = android.system.Os.getuid()

    /** The APK app_process loaded this process from. */
    val apkPath: String = System.getProperty("java.class.path")
        ?: throw IllegalStateException("java.class.path is not set; start through the teksystemd script")

    /** Kernel process name (`prctl`/`--nice-name`); used to verify the peer. */
    val processName: String
        get() = try {
            File("/proc/self/comm").readText().trim()
        } catch (failure: java.io.IOException) {
            ""
        }

    fun tag(role: Role): String = role.processName
}
