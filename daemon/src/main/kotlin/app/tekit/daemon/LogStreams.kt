package app.tekit.daemon

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.RpcError
import app.tekit.protocol.describe
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonNull

/**
 * The daemon side of continuous logging: pipes `logcat -b all -v threadtime` into the App's
 * descriptor and copies a single snapshot of the logcat or kernel buffer into another.
 *
 * The daemon is only a pipe: no files, no configuration, no history. The sink belongs to the
 * stream from the moment one of the start methods accepts it and is closed exactly once when
 * the stream ends. A stream ends when the App closes its read end (the next write then fails), when
 * the child process stops producing output, or when reading or writing fails. Work runs on worker
 * threads so the binder thread returns at once.
 */
internal class LogStreams {
    private val workers: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, WORKER_NAME).apply { isDaemon = true }
    }

    fun startLogcat(sink: ParcelFileDescriptor, callback: IDaemonCallback) {
        workers.execute { stream(LOGCAT, sink, callback) }
    }

    fun startDmesg(sink: ParcelFileDescriptor, callback: IDaemonCallback) {
        workers.execute { stream(DMESG, sink, callback) }
    }

    fun startLogcatDump(sink: ParcelFileDescriptor, callback: IDaemonCallback) {
        workers.execute { stream(LOGCAT + "-d", sink, callback) }
    }

    private fun stream(command: List<String>, sink: ParcelFileDescriptor, callback: IDaemonCallback) {
        val name = command.first().substringAfterLast('/')
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (failure: Exception) {
            Log.w(TAG, "could not run $name", failure)
            closeQuietly(sink)
            val code = if (failure is SecurityException) ErrorCode.PERMISSION_DENIED else ErrorCode.INTERNAL
            deliver(callback, failureFrame(code, "could not run $name: ${failure.describe()}"))
            return
        }
        var error: RpcError? = null
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(sink).use { output ->
                process.inputStream.use { input -> copy(input, output) }
            }
            error = exitError(name, process)?.also { Log.w(TAG, it.message) }
        } catch (failure: IOException) {
            // Closing the App's reader ends a continuous stream by breaking the pipe.
            if ((failure.cause as? ErrnoException)?.errno != OsConstants.EPIPE) {
                Log.w(TAG, "the $name stream stopped", failure)
            }
            error = RpcError(ErrorCode.IO_ERROR, "the $name stream stopped: ${failure.describe()}")
        } catch (failure: Throwable) {
            Log.e(TAG, "the $name stream failed", failure)
            error = RpcError(ErrorCode.INTERNAL, "the $name stream failed: ${failure.describe()}")
        } finally {
            if (process.isAlive) {
                process.destroy()
            }
        }
        deliver(callback, error?.let { Frame.Failure(0, it) } ?: Frame.Response(0, JsonNull))
    }

    /** Writes every chunk as it arrives; the pipe never holds more than one read buffer. */
    private fun copy(input: InputStream, output: FileOutputStream) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) {
                return
            }
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    /** The child closed its output; a nonzero exit or a stuck process is a stream failure. */
    private fun exitError(name: String, process: Process): RpcError? {
        val exited = try {
            process.waitFor(EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            return RpcError(ErrorCode.TIMEOUT, "waiting for $name was interrupted")
        }
        if (!exited) {
            return RpcError(ErrorCode.TIMEOUT, "$name did not exit after its output ended")
        }
        val code = process.exitValue()
        return if (code == 0) null else RpcError(ErrorCode.INTERNAL, "$name exited with code $code")
    }

    private fun deliver(callback: IDaemonCallback, frame: Frame) {
        try {
            callback.onFrame(FrameCodec.encode(frame))
        } catch (failure: RemoteException) {
            Log.w(TAG, "could not deliver the end of a log stream: ${failure.describe()}")
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not deliver the end of a log stream: ${failure.describe()}", failure)
        }
    }

    private fun failureFrame(code: ErrorCode, message: String): Frame =
        Frame.Failure(0, RpcError(code, message))

    private fun closeQuietly(sink: ParcelFileDescriptor) {
        try {
            sink.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a log sink: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-logs"
        const val WORKER_NAME = "tekit-log-stream"
        const val BUFFER_BYTES = 8 * 1024
        const val EXIT_TIMEOUT_SECONDS = 5L

        val LOGCAT = listOf("/system/bin/logcat", "-b", "all", "-v", "threadtime")
        val DMESG = listOf("/system/bin/dmesg", "-r")
    }
}
