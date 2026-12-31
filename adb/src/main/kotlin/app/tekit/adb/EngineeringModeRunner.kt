package app.tekit.adb

import android.content.ComponentName
import android.util.Log
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.Step
import app.tekit.activation.UiAutomationSource
import app.tekit.activation.WindowSource
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/**
 * The one engineering-mode command path shared by row registration and daemon replacement.
 *
 * The vendor page is only a launcher. Row registration writes an absolute script under [DIR] and
 * submits `/system/bin/sh <script>`; daemon replacement submits an `app_process` command directly.
 * Each run opens the page, connects `UiAutomation` once on the main thread, drives
 * [EngineerModeAutomator] until the command has been submitted, waits for the caller's result, and
 * disconnects the automation on every path.
 */
internal object EngineeringModeRunner {
    const val DIR = "/sdcard/tekit"
    const val COMMAND_TIMEOUT_MS = 60_000L

    private const val TAG = "tekit-adb"
    private const val START_TIMEOUT_MS = 10_000L
    private const val POLL_INTERVAL_MS = 200L

    /** Opens the engineering-mode activity and fails unless `am start` reports success. */
    fun open() {
        val component = ComponentName(
            Endpoints.ENGINEER_MODE_PACKAGE,
            Endpoints.ENGINEER_MODE_ACTIVITY,
        ).flattenToShortString()
        val result = ShellCommands.am(
            listOf("start", "-W", "-n", component),
            START_TIMEOUT_MS,
        )
        if (!result.succeeded) {
            throw BootstrapFailure("could not open the engineering mode: ${result.describe()}")
        }
        if (result.output.contains("Error:")) {
            throw BootstrapFailure("am start did not open the engineering mode: ${result.output}")
        }
        Log.i(TAG, "engineering mode started")
    }

    /**
     * Deletes [stalePaths], writes [script] to [scriptPath], submits [command], then runs
     * [awaitResult]. [failureDetail] is appended to automation failures so the operator sees the
     * script log; it may read files the script writes.
     *
     * `UiAutomation` binds its connection to the calling thread, so this must run on the main
     * thread after `Looper.prepareMainLooper()`.
     */
    fun submit(
        command: String,
        scriptPath: String,
        script: String,
        stalePaths: List<String>,
        awaitResult: () -> Unit,
        failureDetail: () -> String,
    ) {
        prepareDirectory(stalePaths)
        writeScript(scriptPath, script)
        driveAndAwait(command, awaitResult, failureDetail)
    }

    /** Submits [command] directly, without a script file, then runs [awaitResult]. */
    fun submit(command: String, awaitResult: () -> Unit) {
        driveAndAwait(command, awaitResult) { "" }
    }

    private fun driveAndAwait(
        command: String,
        awaitResult: () -> Unit,
        failureDetail: () -> String,
    ) {
        val source = try {
            UiAutomationSource.connect()
        } catch (failure: IllegalStateException) {
            throw BootstrapFailure("could not start UiAutomation: ${failure.describe()}", failure)
        }
        try {
            drive(source, command, failureDetail)
            awaitResult()
        } finally {
            source.close()
        }
    }

    /** Recreates the shared script directory and removes the markers of an earlier run. */
    private fun prepareDirectory(stalePaths: List<String>) {
        val directory = File(DIR)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw BootstrapFailure("could not create $DIR")
        }
        for (path in stalePaths) {
            val stale = File(path)
            if (stale.exists() && !stale.delete()) {
                throw BootstrapFailure("could not delete the stale $path")
            }
        }
    }

    private fun writeScript(scriptPath: String, script: String) {
        val scriptFile = File(scriptPath)
        try {
            scriptFile.writeText(script)
        } catch (failure: IOException) {
            throw BootstrapFailure(
                "could not write $scriptPath: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "not allowed to write $scriptPath: ${failure.describe()}",
                failure,
            )
        }
        Log.i(TAG, "wrote $scriptPath")
    }

    private fun drive(
        source: WindowSource,
        command: String,
        failureDetail: () -> String,
    ) {
        val automator = EngineerModeAutomator(source, command)
        val deadline = System.currentTimeMillis() + COMMAND_TIMEOUT_MS
        while (true) {
            when (automator.tick()) {
                Step.DONE -> {
                    Log.i(TAG, "submitted \"$command\"")
                    return
                }
                Step.FAILED -> throw BootstrapFailure(
                    "the engineering mode did not submit \"$command\": " +
                        (automator.failure ?: "unknown reason") +
                        failureDetail(),
                )
                else -> Unit
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw BootstrapFailure(
                    "the engineering mode did not submit \"$command\" within " +
                        "$COMMAND_TIMEOUT_MS ms (step ${automator.step})" +
                        failureDetail(),
                )
            }
            try {
                Thread.sleep(minOf(remaining, POLL_INTERVAL_MS))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BootstrapFailure(
                    "interrupted while driving the engineering mode",
                    interrupted,
                )
            }
        }
    }

    /** Reads one marker file, mapping I/O failures to an operator-facing message. */
    fun readText(file: File): String = try {
        file.readText()
    } catch (failure: IOException) {
        throw BootstrapFailure("could not read ${file.path}: ${failure.describe()}", failure)
    }

    /** The last [maxLines] of a script log, or a note that it is missing or unreadable. */
    fun logTail(path: String, maxLines: Int): String {
        val log = File(path)
        if (!log.isFile) return "(no $path)"
        val lines = try {
            log.readLines()
        } catch (failure: IOException) {
            return "(cannot read $path: ${failure.describe()})"
        }
        if (lines.isEmpty()) return "(empty)"
        return lines.takeLast(maxLines).joinToString("\n")
    }
}
