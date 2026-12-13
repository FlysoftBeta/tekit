package app.tekit

import app.tekit.protocol.Endpoints

/**
 * Builds the engineering-mode Adb shell command that starts tekit-daemon from the installed App APK.
 *
 * The command is entered as one shell line inside the vendor page, so [sourceDir] is single-quoted
 * and every embedded quote is closed, escaped and reopened (`'\''`). The class name is wire-visible:
 * changing it breaks every already-provisioned device.
 */
object DaemonCommand {
    fun command(sourceDir: String): String {
        require(sourceDir.isNotBlank()) { "the App APK source directory is blank" }
        val quoted = "'${sourceDir.replace("'", "'\\''")}'"
        return "CLASSPATH=$quoted $APP_PROCESS $SYSTEM_BIN" +
            " --nice-name=${Endpoints.DAEMON_NICE_NAME} $MAIN_CLASS $ARG_BOOT"
    }

    private const val APP_PROCESS = "/system/bin/app_process"
    private const val SYSTEM_BIN = "/system/bin"
    private const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
    private const val ARG_BOOT = "boot"
}
