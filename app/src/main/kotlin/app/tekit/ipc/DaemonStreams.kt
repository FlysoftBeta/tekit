package app.tekit.ipc

import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred

/** One file the daemon reads from a pipe: what it must hash to and how to open its bytes again. */
internal class StreamedFile(
    val size: Long,
    val md5: String,
    private val open: () -> InputStream,
) {
    /** Copies the bytes into [sink]. */
    fun writeTo(sink: OutputStream) {
        open().use { input -> input.copyTo(sink, COPY_BUFFER_BYTES) }
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}

/** Source error and whether the reliable pipe reported invalid input to its reader. */
internal class DaemonStreamWriteException(
    cause: Throwable,
    val inputRejected: Boolean,
    val callFailure: Throwable,
) : IOException(cause.message, cause)

/**
 * Hands streams to a descriptor call of tekit-daemon through reliable pipes, so no file is written.
 *
 * One writer thread fills the pipes in order while [stream]'s call runs; the daemon reads them in
 * the same order. A writer that succeeds closes its pipe normally; one that fails closes it with an
 * error, which the daemon sees when it checks the pipe, and closes the pipes after it the same way.
 * A failure of the source (a read error, a failed check while streaming) is what the caller gets,
 * because it explains the daemon's refusal; a pipe the daemon stopped reading only ends the writer.
 */
internal object DaemonStreams {
    private const val TAG = "DaemonStreams"

    suspend fun <R> stream(
        writers: List<(OutputStream) -> Unit>,
        call: suspend (List<ParcelFileDescriptor>) -> R,
    ): R {
        val sourceFailure = AtomicReference<SourceFailure?>()
        val aborted = AtomicBoolean(false)
        val pipes = ArrayList<Array<ParcelFileDescriptor>>(writers.size)
        try {
            repeat(writers.size) { pipes += ParcelFileDescriptor.createReliablePipe() }
            val writeEnds = pipes.map { it[1] }
            thread(name = "daemon-stream", isDaemon = true) {
                writeAll(writers, writeEnds, sourceFailure, aborted)
            }
        } catch (failure: Exception) {
            pipes.forEach { pair -> pair.forEach(::closeQuietly) }
            throw RpcException(ErrorCode.UNAVAILABLE, "无法准备传输管道：${failure.describe()}", failure)
        }
        try {
            return call(pipes.map { it[0] })
        } catch (failure: CancellationException) {
            aborted.set(true)
            throw failure
        } catch (failure: Throwable) {
            aborted.set(true)
            val source = sourceFailure.get()
            if (source != null && source.cause !== failure && failure is Exception) {
                val streamFailure = DaemonStreamWriteException(source.cause, source.inputRejected.await(), failure)
                streamFailure.addSuppressed(failure)
                throw streamFailure
            }
            throw failure
        }
    }

    private data class SourceFailure(val cause: Throwable, val inputRejected: CompletableDeferred<Boolean>)

    private fun writeAll(
        writers: List<(OutputStream) -> Unit>,
        ends: List<ParcelFileDescriptor>,
        sourceFailure: AtomicReference<SourceFailure?>,
        aborted: AtomicBoolean,
    ) {
        writers.forEachIndexed { index, write ->
            val end = ends[index]
            val sink = PipeSink(FileOutputStream(end.fileDescriptor), aborted)
            try {
                write(sink)
            } catch (failure: Throwable) {
                val rejected = CompletableDeferred<Boolean>()
                if (!sink.failed) sourceFailure.set(SourceFailure(failure, rejected))
                try {
                    rejected.complete(closeWithError(end, failure.describe()))
                } finally {
                    rejected.complete(false)
                }
                ends.drop(index + 1).forEach { closeWithError(it, "an earlier file failed") }
                if (failure !is Exception) throw failure
                return
            }
            try {
                end.close()
            } catch (failure: IOException) {
                sourceFailure.set(SourceFailure(failure, CompletableDeferred(false)))
                ends.drop(index + 1).forEach { closeWithError(it, "an earlier file failed") }
                return
            }
        }
    }

    private fun closeWithError(end: ParcelFileDescriptor, message: String): Boolean {
        try {
            end.closeWithError(message)
            return true
        } catch (failure: IOException) {
            Log.w(TAG, "could not close an install pipe: ${failure.describe()}")
            return false
        }
    }

    private fun closeQuietly(descriptor: ParcelFileDescriptor) {
        try {
            descriptor.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close an install pipe: ${failure.describe()}")
        }
    }

    /** The write end of one pipe; it records whether the pipe, not the source, failed. */
    private class PipeSink(
        private val output: FileOutputStream,
        private val aborted: AtomicBoolean,
    ) : OutputStream() {
        var failed = false
            private set

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (aborted.get()) {
                failed = true
                throw IOException("the install call ended")
            }
            try {
                output.write(b, off, len)
            } catch (failure: IOException) {
                failed = true
                throw failure
            }
        }
    }
}
