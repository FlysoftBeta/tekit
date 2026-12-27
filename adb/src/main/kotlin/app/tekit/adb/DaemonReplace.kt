package app.tekit.adb

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/**
 * Installer and reinstall path for the daemon. The new APK always asks the uid-1000 daemon to
 * replace a live holder explicitly; no version comparison participates in the decision.
 */
internal object DaemonReplaceChannel {
    private const val TAG = "tekit-adb"
    private const val SCRIPT = "daemon-replace.sh"
    private const val STARTED = "daemon-replace.started"
    private const val LOG = "daemon-replace.log"
    private const val COMMAND = "/system/bin/sh ${EngineeringModeRunner.DIR}/$SCRIPT"
    private const val REPLACE_TIMEOUT_MS = 40_000L

    fun replace(systemContext: Context) {
        val info = try {
            systemContext.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            throw BootstrapFailure("installed App metadata is unavailable: ${failure.describe()}", failure)
        }
        val sourceDir = info.applicationInfo?.sourceDir
            ?: throw BootstrapFailure("the installed App has no sourceDir")
        val before = daemonPids()
        val quoted = "'${sourceDir.replace("'", "'\\''")}'"
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("exec >${path(LOG)} 2>&1")
            appendLine("echo started > ${path(STARTED)}")
            appendLine("CLASSPATH=$quoted")
            appendLine("export CLASSPATH")
            appendLine(
                "/system/bin/app_process /system/bin --nice-name=${Endpoints.DAEMON_NICE_NAME} " +
                    "app.tekit.daemon.DaemonMain boot --replace",
            )
        }
        EngineeringModeRunner.open()
        EngineeringModeRunner.submit(
            command = COMMAND,
            scriptPath = path(SCRIPT),
            script = script,
            stalePaths = listOf(path(STARTED), path(LOG)),
            awaitResult = { awaitStarted() },
            failureDetail = {
                "\n${path(LOG)} tail:\n" + EngineeringModeRunner.logTail(path(LOG), 40)
            },
        )
        awaitReplacement(before)
    }

    private fun awaitStarted() {
        val started = File(path(STARTED))
        val deadline = SystemClock.elapsedRealtime() + EngineeringModeRunner.COMMAND_TIMEOUT_MS
        while (!started.isFile) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw BootstrapFailure(
                    "the Adb shell page did not run \"$COMMAND\"\n${path(LOG)} tail:\n" +
                        EngineeringModeRunner.logTail(path(LOG), 40),
                )
            }
            SystemClock.sleep(200)
        }
    }

    private fun awaitReplacement(before: Set<Int>) {
        val deadline = SystemClock.elapsedRealtime() + REPLACE_TIMEOUT_MS
        while (true) {
            val current = daemonPids()
            if (current.isNotEmpty() && before.none { it in current }) {
                Log.i(TAG, "daemon replaced: before=$before now=$current")
                return
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw BootstrapFailure(
                    "the legacy daemon did not yield to the replacement daemon " +
                        "(before=$before now=$current)\n${path(LOG)} tail:\n" +
                        EngineeringModeRunner.logTail(path(LOG), 40),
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

    private fun path(name: String): String = "${EngineeringModeRunner.DIR}/$name"
}
