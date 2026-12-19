package app.tekit.ipc

import app.tekit.protocol.DaemonLaunch

/**
 * The App-facing entry point of the engineering-mode command that starts tekit-daemon from the
 * installed App APK. The command and its checks are shared with the adb bootstrap through
 * [DaemonLaunch], so both paths start the same daemon process.
 */
object DaemonCommand {
    fun command(sourceDir: String, userId: Int): String = DaemonLaunch.command(sourceDir, userId)

    /** Shared-storage file of the log buffer, opened after the first unlock. */
    const val LOG_BUFFER_PATH = DaemonLaunch.LOG_BUFFER_PATH
}
