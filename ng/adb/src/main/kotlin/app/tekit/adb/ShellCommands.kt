package app.tekit.adb

import app.tekit.protocol.describe
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One finished system CLI invocation, with both streams and the exit code. */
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

    fun requireSuccess(what: String) {
        if (!succeeded) {
            throw BootstrapFailure("$what failed: ${describe()}")
        }
    }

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
 * Runs the `/system/bin` CLIs the bootstrap needs. Each command is an argument vector, never a
 * shell string: the only command that must be a string is the `content` row command, which is
 * typed into the engineering-mode Adb shell and is owned by [SelfRowCommand].
 *
 * The child inherits the bootstrap's uid (shell, 2000). That is enough for `settings`, `pm`,
 * `appops` and `am`; it is deliberately not enough for the OEM provider, which is why `content`
 * is absent here.
 */
internal object ShellCommands {
    const val SETTINGS = "/system/bin/settings"
    const val PM = "/system/bin/pm"
    const val APPOPS = "/system/bin/appops"
    const val AM = "/system/bin/am"
    const val TIMEOUT_MS = 30_000L

    /** Reads a settings value; null when it is unset (`settings get` prints `null`). */
    fun settingsGet(namespace: String, key: String): String? {
        val result = run(listOf(SETTINGS, "get", namespace, key))
        result.requireSuccess("settings get $namespace $key")
        val value = result.stdout.trim()
        return value.takeUnless { it.isEmpty() || it == "null" }
    }

    fun settingsPut(namespace: String, key: String, value: String) {
        run(listOf(SETTINGS, "put", namespace, key, value))
            .requireSuccess("settings put $namespace $key")
    }

    fun pm(args: List<String>): ShellResult = run(listOf(PM) + args)

    fun appops(args: List<String>): ShellResult = run(listOf(APPOPS) + args)

    fun am(args: List<String>, timeoutMs: Long = TIMEOUT_MS): ShellResult =
        run(listOf(AM) + args, timeoutMs)

    fun run(argv: List<String>, timeoutMs: Long = TIMEOUT_MS): ShellResult {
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
