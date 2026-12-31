package app.tekit.adb

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.IOException

/**
 * Installer and reinstall path for the daemon. The new APK always asks the uid-1000 daemon to
 * replace a live holder explicitly; no version comparison participates in the decision.
 */
internal object DaemonReplaceChannel {
    private const val TAG = "tekit-adb"
    private const val REPLACE_TIMEOUT_MS = 40_000L
    private const val APP_PROCESS = "/system/bin/app_process"
    private const val SYSTEM_BIN = "/system/bin"
    private const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
    private const val ARG_REPLACE = "--replace"

    /**
     * The `app_process` command for the installed App's daemon. The page splits its input on
     * whitespace and execs it without a shell, so [sourceDir] must not contain whitespace.
     */
    fun command(sourceDir: String): String {
        require(sourceDir.isNotBlank()) { "the installed App APK path is blank" }
        require(sourceDir.none { it.isWhitespace() }) {
            "the installed App APK path contains whitespace: \"$sourceDir\""
        }
        return listOf(
            APP_PROCESS,
            "-Djava.class.path=$sourceDir",
            SYSTEM_BIN,
            "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
            MAIN_CLASS,
            ARG_REPLACE,
        ).joinToString(" ")
    }

    fun replace(systemContext: Context) {
        val info = try {
            systemContext.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            throw BootstrapFailure("installed App metadata is unavailable: ${failure.describe()}", failure)
        }
        val sourceDir = info.applicationInfo?.sourceDir
            ?: throw BootstrapFailure("the installed App has no sourceDir")
        val command = try {
            command(sourceDir)
        } catch (failure: IllegalArgumentException) {
            throw BootstrapFailure("cannot build the daemon replace command: ${failure.describe()}", failure)
        }
        val before = daemonPids()
        EngineeringModeRunner.open()
        EngineeringModeRunner.submit(
            command = command,
            awaitResult = { awaitReplacement(before, command) },
        )
    }

    private fun awaitReplacement(before: Set<Int>, command: String) {
        val deadline = SystemClock.elapsedRealtime() + REPLACE_TIMEOUT_MS
        while (true) {
            val current = daemonPids()
            if (current.isNotEmpty() && before.none { it in current }) {
                Log.i(TAG, "daemon replaced: before=$before now=$current")
                return
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw BootstrapFailure(
                    "the engineering-mode page did not replace the daemon with \"$command\" " +
                        "within $REPLACE_TIMEOUT_MS ms (before=$before now=$current)",
                )
            }
            SystemClock.sleep(250)
        }
    }

    private fun daemonPids(): Set<Int> = try {
        val process = ProcessBuilder("/system/bin/pidof", Endpoints.DAEMON_NICE_NAME)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroy()
            emptySet()
        } else {
            output.split(Regex("\\s+")).mapNotNull { it.trim().toIntOrNull() }.toSet()
        }
    } catch (failure: IOException) {
        Log.w(TAG, "could not read running daemon pids: ${failure.describe()}", failure)
        emptySet()
    }
}
