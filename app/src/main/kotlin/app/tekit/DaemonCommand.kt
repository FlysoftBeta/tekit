package app.tekit

import app.tekit.protocol.Endpoints

/**
 * Builds the engineering-mode command that starts tekit-daemon from the installed App APK.
 *
 * The vendor page splits its input on whitespace and does not expand shell quoting, so [command]
 * is one line with no quotes: `env` supplies CLASSPATH and `app_process` starts the daemon. The
 * class name is wire-visible: changing it breaks every already-provisioned device.
 */
object DaemonCommand {
    /**
     * The page command. [sourceDir] is the installed App APK directory from
     * `ApplicationInfo.sourceDir` and must contain no whitespace; [userId] is the App's current
     * user, and the daemon runs for that user.
     */
    fun command(sourceDir: String, userId: Int): String {
        require(sourceDir.isNotBlank()) { "the App APK source directory is blank" }
        require(sourceDir.none { it.isWhitespace() }) {
            "the App APK source directory contains whitespace"
        }
        require(userId in MIN_USER_ID..MAX_USER_ID) {
            "the user id $userId is outside $MIN_USER_ID..$MAX_USER_ID"
        }
        return "$ENV CLASSPATH=$sourceDir $APP_PROCESS $SYSTEM_BIN" +
            " --nice-name=${Endpoints.DAEMON_NICE_NAME} $MAIN_CLASS $ARG_BOOT $userId"
    }

    /** Shared-storage file of the log buffer, opened after the first unlock. */
    const val LOG_BUFFER_PATH = "/sdcard/tekit/logbuffer"

    private const val ENV = "/system/bin/env"
    private const val APP_PROCESS = "/system/bin/app_process"
    private const val SYSTEM_BIN = "/system/bin"
    private const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
    private const val ARG_BOOT = "boot"
    private const val MIN_USER_ID = 0
    private const val MAX_USER_ID = 99_999
}
