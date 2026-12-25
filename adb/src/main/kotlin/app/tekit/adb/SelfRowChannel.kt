package app.tekit.adb

import android.util.Log
import app.tekit.protocol.Endpoints
import java.io.File

/**
 * Writes tekit's self `APP_INFO` row through the engineering-mode `Adb shell` page (uid 1000).
 *
 * The row command and its markers stay on `/sdcard`, the only storage uid 2000 and the page's uid
 * 1000 both reach. The command runs only after the row is present; callers register this row
 * before unhiding tekit so MDM never sees an installed package without its self row.
 */
internal object SelfRowChannel {
    private const val TAG = "tekit-adb"
    private const val SCRIPT_NAME = "row.sh"
    private const val STATUS_NAME = "row.status"
    private const val STARTED_NAME = "row.started"
    private const val LOG_NAME = "row.log"
    private const val CHECK_NAME = "row-check.log"
    private const val LOG_TAIL_LINES = 40
    private const val POLL_INTERVAL_MS = 200L
    private const val COMMAND = "/system/bin/sh ${EngineeringModeRunner.DIR}/$SCRIPT_NAME"

    /** Opens the engineering mode and waits until the self row is present. */
    fun register(metadata: ApkMetadata) {
        val row = SelfRowCommand.fromApk(metadata)
        EngineeringModeRunner.open()
        EngineeringModeRunner.submit(
            command = COMMAND,
            scriptPath = path(SCRIPT_NAME),
            script = rowScript(row),
            stalePaths = listOf(
                path(STATUS_NAME),
                path(STARTED_NAME),
                path(LOG_NAME),
                path(CHECK_NAME),
            ),
            awaitResult = { awaitRowResult() },
            failureDetail = { rowFailureDetail() },
        )
    }

    /**
     * The script reports its own result. `exec` redirects every line of the row command and the
     * check query to the log; the status line is written last, also when the row command failed.
     */
    private fun rowScript(row: SelfRow): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("exec >${path(LOG_NAME)} 2>&1")
        appendLine("echo started > ${path(STARTED_NAME)}")
        appendLine(SelfRowCommand.full(row))
        appendLine("rc=$?")
        appendLine("${SelfRowCommand.query()} > ${path(CHECK_NAME)} 2>&1")
        appendLine(
            "if grep -q ${Endpoints.APP_PACKAGE} ${path(CHECK_NAME)}; " +
                "then present=yes; else present=no; fi",
        )
        appendLine("echo \"rc=\$rc present=\$present\" > ${path(STATUS_NAME)}")
    }

    /**
     * Waits for the script's status. A missing started marker means the page did not run the
     * script; a missing status means it started but did not finish. Every failure carries the tail
     * of the row log.
     */
    private fun awaitRowResult() {
        val started = File(path(STARTED_NAME))
        val status = File(path(STATUS_NAME))
        val deadline = System.currentTimeMillis() + EngineeringModeRunner.COMMAND_TIMEOUT_MS
        while (true) {
            if (status.isFile) {
                val text = EngineeringModeRunner.readText(status)
                val parsed = parseRowStatus(text)
                if (parsed == null) {
                    throw BootstrapFailure(
                        "${path(STATUS_NAME)} does not contain rc= and present=: ${text.trim()}" +
                            rowFailureDetail(),
                    )
                }
                if (parsed.rc != 0 || !parsed.present) {
                    throw BootstrapFailure(
                        "the row command finished with rc=${parsed.rc} " +
                            "present=${if (parsed.present) "yes" else "no"}: ${text.trim()}" +
                            rowFailureDetail(),
                    )
                }
                Log.i(TAG, "row command finished: ${text.trim()}")
                return
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                if (!started.isFile) {
                    throw BootstrapFailure(
                        "the Adb shell page did not run \"$COMMAND\": " +
                            "${path(STARTED_NAME)} never appeared" +
                            rowFailureDetail(),
                    )
                }
                throw BootstrapFailure(
                    "\"$COMMAND\" started but did not write ${path(STATUS_NAME)} within " +
                        "${EngineeringModeRunner.COMMAND_TIMEOUT_MS} ms" +
                        rowFailureDetail(),
                )
            }
            try {
                Thread.sleep(minOf(remaining, POLL_INTERVAL_MS))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BootstrapFailure(
                    "interrupted while waiting for ${path(STATUS_NAME)}",
                    interrupted,
                )
            }
        }
    }

    private data class RowStatus(val rc: Int, val present: Boolean)

    private val ROW_RC = Regex("""\brc=(-?\d+)""")
    private val ROW_PRESENT = Regex("""\bpresent=(yes|no)""")

    private fun parseRowStatus(text: String): RowStatus? {
        val rc = ROW_RC.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        val present = ROW_PRESENT.find(text)?.groupValues?.getOrNull(1) ?: return null
        return RowStatus(rc, present == "yes")
    }

    private fun rowFailureDetail(): String =
        "\n${path(LOG_NAME)} tail:\n" + EngineeringModeRunner.logTail(path(LOG_NAME), LOG_TAIL_LINES)

    private fun path(name: String): String = "${EngineeringModeRunner.DIR}/$name"
}
