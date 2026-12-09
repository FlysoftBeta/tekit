package app.tekit.daemon.core.log

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** The system commands the collector runs; each failure is converted to an [RpcException] here. */
internal object LogCommands {
    private const val LOGCAT = "/system/bin/logcat"
    private const val DMESG = "/system/bin/dmesg"
    private const val DUMP_TIMEOUT_SECONDS = 30L
    private const val BUFFER_TIMEOUT_SECONDS = 10L

    /** The buffer sizes tried in order when capture starts. */
    val BUFFER_SIZES = listOf("32M", "16M", "8M", "4M")

    val CONTINUOUS = listOf(LOGCAT, "-b", "all", "-v", "threadtime", "*:D")

    /** Writes everything the log buffers hold now to [target]. */
    fun dumpLogcat(target: File) = dump(listOf(LOGCAT, "-d", "-b", "all", "-v", "threadtime", "*:D"), target)

    /** Replaces [target] with the kernel log; the old content stays when the command fails. */
    fun dumpDmesg(target: File) = dump(listOf(DMESG), target)

    /** Sets the size of every log buffer to [size] (`32M`). */
    fun setBufferSize(size: String) {
        val process = start(listOf(LOGCAT, "-b", "all", "-G", size), redirectOutput = null)
        val output = finish(process, LOGCAT, BUFFER_TIMEOUT_SECONDS) { process.inputStream.bufferedReader().use { it.readText() } }
        if (process.exitValue() != 0) {
            throw RpcException(ErrorCode.INTERNAL, "logcat -G $size failed: ${output.trim()}")
        }
    }

    fun startContinuous(): Process = start(CONTINUOUS, redirectOutput = null)

    private fun dump(command: List<String>, target: File) {
        val name = command.first().substringAfterLast('/')
        val temporary = File(target.path + ".tmp")
        val process = start(command, redirectOutput = temporary)
        try {
            val errors = finish(process, name, DUMP_TIMEOUT_SECONDS) { process.errorStream.bufferedReader().use { it.readText() } }
            if (process.exitValue() != 0) {
                throw RpcException(ErrorCode.INTERNAL, "$name failed: ${errors.trim()}")
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not store the $name output: ${failure.describe()}", failure)
        } finally {
            temporary.delete()
        }
    }

    private fun start(command: List<String>, redirectOutput: File?): Process {
        val builder = ProcessBuilder(command)
        if (redirectOutput == null) builder.redirectErrorStream(true) else builder.redirectOutput(redirectOutput)
        return try {
            builder.start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not run ${command.first()}: ${failure.describe()}", failure)
        }
    }

    /** Waits for [process] to exit within [seconds], then reads its pipe with [read]; the process is gone afterwards. */
    private fun finish(process: Process, name: String, seconds: Long, read: () -> String): String {
        val finished = try {
            process.waitFor(seconds, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            process.destroy()
            throw RpcException(ErrorCode.TIMEOUT, "$name did not finish within ${seconds}s")
        }
        return try {
            read()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not read $name output: ${failure.describe()}", failure)
        }
    }
}
