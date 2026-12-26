package app.tekit.client

import app.tekit.protocol.Endpoints

/**
 * Builds the engineering-mode command that starts tekit-daemon from the installed App APK.
 *
 * The vendor page splits its input on whitespace and treats quotes and environment assignments
 * literally, so [command] is only the path of [SCRIPT_PATH] handed to an absolute `sh`. [script]
 * carries the CLASSPATH assignment and the exec line; [sourceDir] is single-quoted and every
 * embedded quote is closed, escaped and reopened (`'\''`). The class name is wire-visible: changing
 * it breaks every already-provisioned device.
 */
object DaemonCommand {
    fun script(sourceDir: String): String {
        require(sourceDir.isNotBlank()) { "the App APK source directory is blank" }
        val quoted = "'${sourceDir.replace("'", "'\\''")}'"
        return """
            #!/system/bin/sh
            CLASSPATH=$quoted
            export CLASSPATH
            exec $APP_PROCESS $SYSTEM_BIN --nice-name=${Endpoints.DAEMON_NICE_NAME} $MAIN_CLASS $ARG_BOOT
        """.trimIndent() + "\n"
    }

    /** The page command; [SCRIPT_PATH] must already hold [script]. */
    fun command(): String = "$SHELL $SCRIPT_PATH"

    const val SCRIPT_DIR = "/sdcard/tekit"
    const val SCRIPT_PATH = SCRIPT_DIR + "/daemon.sh"

    private const val SHELL = "/system/bin/sh"
    private const val APP_PROCESS = "/system/bin/app_process"
    private const val SYSTEM_BIN = "/system/bin"
    private const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
    private const val ARG_BOOT = "boot"
}
