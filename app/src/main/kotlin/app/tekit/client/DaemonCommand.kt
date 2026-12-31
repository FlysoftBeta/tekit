package app.tekit.client

import app.tekit.protocol.Endpoints

/**
 * Builds the engineering-mode command that starts tekit-daemon from the installed App APK.
 *
 * The vendor page splits its input on whitespace and execs the argv without a shell, so every
 * token is literal; [sourceDir] must contain no whitespace. The class name is wire-visible:
 * changing it breaks every already-provisioned device.
 */
object DaemonCommand {
    /** The shared directory for the App's log buffer. */
    const val SCRIPT_DIR = "/sdcard/tekit"

    /** The main user's automatic activation: starts the daemon with no options. */
    fun main(sourceDir: String): String = command(sourceDir)

    /** Companion activation: jumps to user 0, where the daemon takes over and opens Companion. */
    fun companion(sourceDir: String): String =
        command(sourceDir, ARG_REPLACE, ARG_JUMP_ENGINEER_MODE, ARG_OPEN_COMPANION)

    /** The page command; [args] follow `DaemonMain` on the command line. */
    fun command(sourceDir: String, vararg args: String): String {
        require(sourceDir.isNotBlank()) { "the App APK source directory is blank" }
        require(sourceDir.none { it.isWhitespace() }) {
            "the App APK source directory contains whitespace: \"$sourceDir\""
        }
        return listOf(
            APP_PROCESS,
            "-cp",
            sourceDir,
            SYSTEM_BIN,
            "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
            MAIN_CLASS,
            *args,
        ).joinToString(" ")
    }

    private const val APP_PROCESS = "/system/bin/app_process"
    private const val SYSTEM_BIN = "/system/bin"
    private const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
    private const val ARG_REPLACE = "--replace"
    private const val ARG_JUMP_ENGINEER_MODE = "--jump-engineermode"
    private const val ARG_OPEN_COMPANION = "--open-companion"
}
