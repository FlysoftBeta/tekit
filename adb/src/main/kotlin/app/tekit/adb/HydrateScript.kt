package app.tekit.adb

import app.tekit.protocol.Endpoints
import java.io.File

/**
 * Builds and submits `/sdcard/tekit/hydrate.sh` through the engineering-mode `Adb shell` page.
 *
 * The script starts the installed App's `DaemonMain` with the `hydrate` entry. It is the boot
 * command's internal launcher and is not a user-facing hydrate entry. The entry point decides
 * between starting a fresh daemon and handing the request to an existing one through its instance
 * lock, so this helper never stops or replaces a running daemon.
 */
internal object HydrateScript {
    private const val SCRIPT_NAME = "hydrate.sh"
    private const val ANCHOR_NAME = "hydrate.started"
    private const val LOG_NAME = "hydrate.log"
    private const val COMMAND = "/system/bin/sh ${EngineeringModeRunner.DIR}/$SCRIPT_NAME"
    private const val APP_PROCESS = "/system/bin/app_process"
    private const val SYSTEM_BIN = "/system/bin"
    private const val DAEMON_CLASS = "app.tekit.daemon.DaemonMain"
    private const val ARG_HYDRATE = "hydrate"
    private const val LOG_TAIL_LINES = 40
    private const val POLL_INTERVAL_MS = 200L

    /** Opens the engineering mode and waits until the script has run. */
    fun submit(apkPath: String) {
        EngineeringModeRunner.open()
        EngineeringModeRunner.submit(
            command = COMMAND,
            scriptPath = scriptPath(),
            script = script(apkPath),
            stalePaths = listOf(anchorPath(), logPath()),
            awaitResult = { awaitStarted() },
            failureDetail = { failureDetail() },
        )
    }

    /**
     * The script records that it ran before replacing itself with the daemon. It never writes the
     * App's `/sdcard/tekit/daemon.sh` and does not touch the normal activation script.
     */
    private fun script(apkPath: String): String {
        if (apkPath.isBlank()) {
            throw BootstrapFailure("the installed App APK path is blank")
        }
        val quoted = "'${apkPath.replace("'", "'\\''")}'"
        return """
            #!/system/bin/sh
            echo started > ${anchorPath()}
            exec >${logPath()} 2>&1
            CLASSPATH=$quoted
            export CLASSPATH
            exec $APP_PROCESS $SYSTEM_BIN --nice-name=${Endpoints.DAEMON_NICE_NAME} $DAEMON_CLASS $ARG_HYDRATE
        """.trimIndent() + "\n"
    }

    private fun awaitStarted() {
        val anchor = File(anchorPath())
        val deadline = System.currentTimeMillis() + EngineeringModeRunner.COMMAND_TIMEOUT_MS
        while (true) {
            if (anchor.isFile) {
                return
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw BootstrapFailure(
                    "\"$COMMAND\" did not write ${anchorPath()} within " +
                        "${EngineeringModeRunner.COMMAND_TIMEOUT_MS} ms" +
                        failureDetail(),
                )
            }
            try {
                Thread.sleep(minOf(remaining, POLL_INTERVAL_MS))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BootstrapFailure(
                    "interrupted while waiting for ${anchorPath()}",
                    interrupted,
                )
            }
        }
    }

    private fun failureDetail(): String =
        "\n${logPath()} tail:\n" +
            EngineeringModeRunner.logTail(logPath(), LOG_TAIL_LINES)

    private fun scriptPath(): String = "${EngineeringModeRunner.DIR}/$SCRIPT_NAME"

    private fun anchorPath(): String = "${EngineeringModeRunner.DIR}/$ANCHOR_NAME"

    private fun logPath(): String = "${EngineeringModeRunner.DIR}/$LOG_NAME"
}
