package app.tekit.adb

import app.tekit.protocol.describe
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One finished `am` invocation, with both streams and the exit code. */
internal data class ShellResult(
    val argv: List<String>,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val timedOut: Boolean,
) {
    val succeeded: Boolean get() = !timedOut && exitCode == 0

    /** stdout then stderr, trimmed and with the empty stream omitted. */
    val output: String
        get() = listOf(stdout, stderr)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .joinToString("\n")

    fun describe(): String {
        val command = argv.joinToString(" ")
        if (timedOut) {
            return "$command timed out"
        }
        if (exitCode == 0) {
            return command
        }
        val detail = output.take(MAX_DESCRIBED_OUTPUT).takeIf { it.isNotEmpty() }
        return if (detail == null) {
            "$command exited with $exitCode"
        } else {
            "$command exited with $exitCode: $detail"
        }
    }

    private companion object {
        const val MAX_DESCRIBED_OUTPUT = 2_000
    }
}

/**
 * Runs the `/system/bin` CLIs the bootstrap needs: `am start -W`, `pidof` and a generic shell
 * command.
 *
 * Activity launch is the only step without a shell-usable Android API: an `app_process` started by
 * adb has no ActivityManager ProcessRecord, so neither `Context.startActivity` nor
 * `IActivityManager.startActivity` can be used. Settings, AppOps and package installation go
 * through their system services instead.
 *
 * The child inherits the bootstrap's uid (shell, 2000).
 */
internal object ShellCommands {
    const val AM = "/system/bin/am"
    const val SH = "/system/bin/sh"
    const val PIDOF = "/system/bin/pidof"
    const val TIMEOUT_MS = 30_000L

    fun am(args: List<String>, timeoutMs: Long = TIMEOUT_MS): ShellResult =
        run(listOf(AM) + args, timeoutMs)

    /**
     * Starts [component] and delivers the bootstrap intent when the activity already exists.
     */
    fun startApp(
        component: String,
        extras: List<Pair<String, String>> = emptyList(),
        userId: Int? = null,
    ): ShellResult = am(startAppArgs(component, extras, userId))

    internal fun startAppArgs(
        component: String,
        extras: List<Pair<String, String>> = emptyList(),
        userId: Int? = null,
    ): List<String> {
        val args = mutableListOf("start", "-W", "--activity-clear-top", "--activity-single-top", "-n", component)
        if (userId != null) {
            requireValidUserId(userId)
            args += "--user"
            args += userId.toString()
        }
        for ((key, value) in extras) {
            args += "--es"
            args += key
            args += value
        }
        return args
    }

    /** Runs [command] through the system shell; the caller supplies the complete command text. */
    fun shell(command: String, timeoutMs: Long = TIMEOUT_MS): ShellResult {
        if (command.isBlank()) {
            throw BootstrapFailure("cannot run a blank shell command")
        }
        return run(shellArgs(command), timeoutMs)
    }

    internal fun shellArgs(command: String): List<String> = listOf(SH, "-c", command)

    /** Looks up the running process ids of [name]. */
    fun pidof(name: String, timeoutMs: Long = TIMEOUT_MS): ShellResult {
        if (name.isBlank()) {
            throw BootstrapFailure("cannot look up a blank process name")
        }
        return run(pidofArgs(name), timeoutMs)
    }

    internal fun pidofArgs(name: String): List<String> = listOf(PIDOF, name)

    private fun run(argv: List<String>, timeoutMs: Long = TIMEOUT_MS): ShellResult {
        if (argv.isEmpty()) {
            throw BootstrapFailure("cannot run an empty command")
        }
        val process = try {
            ProcessBuilder(argv).start()
        } catch (failure: IOException) {
            throw BootstrapFailure("could not run ${argv.first()}: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "not allowed to run ${argv.first()}: ${failure.describe()}",
                failure,
            )
        }
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val stdoutReader = drain(process.inputStream, stdout)
        val stderrReader = drain(process.errorStream, stderr)
        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            throw BootstrapFailure("interrupted while running ${argv.first()}", interrupted)
        }
        if (!finished) {
            process.destroyForcibly()
        }
        try {
            process.waitFor()
            stdoutReader.join()
            stderrReader.join()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BootstrapFailure("interrupted while reading ${argv.first()} output", interrupted)
        }
        return ShellResult(
            argv = argv,
            stdout = stdout.toString(),
            stderr = stderr.toString(),
            exitCode = process.exitValue(),
            timedOut = !finished,
        )
    }

    private fun drain(stream: InputStream, target: StringBuilder): Thread =
        thread(name = "bootstrap-shell", isDaemon = true) {
            try {
                stream.bufferedReader().use { reader ->
                    val buffer = CharArray(4 * 1024)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        target.append(buffer, 0, count)
                    }
                }
            } catch (failure: IOException) {
                target.append("\n<output stream closed: ${failure.message}>")
            }
        }
}
