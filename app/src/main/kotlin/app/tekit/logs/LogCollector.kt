package app.tekit.logs

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import app.tekit.DaemonClient
import app.tekit.DaemonRegistry
import app.tekit.bridge.IDaemonCallback
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.LogCollectConfig
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The App-side owner of continuous log capture.
 *
 * While enabled it holds one logcat pipe from tekit-daemon and feeds [session], which decides what
 * is stored. Beside the reader a worker writes the stored lines to the file, reads dmesg snapshots
 * while an event is open and fetches the whole logcat buffer for the events that ask for it.
 *
 * The daemon only writes into pipes. If this process dies the descriptors close, the daemon's
 * stream ends and the next App start reopens the stream when the configuration is still enabled.
 * [start] is idempotent: a running stream keeps going and only its configuration is replaced.
 */
internal class LogCollector(
    private val session: LogSession,
    private val daemon: DaemonClient,
    private val scope: CoroutineScope,
    private val listener: Listener,
) {
    interface Listener {
        /** Stored lines, events or the collecting flag changed. */
        fun onCollectorChanged()

        /** A capture failure that must be shown to the user; capture itself keeps running. */
        fun onCollectorError(message: String)
    }

    private val lock = Any()

    /** One stream feeds [session] at a time; the next waits until the last has ended its events. */
    private val streamLock = Mutex()
    private val clock = KernelClock()
    private val work = Channel<Unit>(Channel.CONFLATED)
    private var captureJob: Job? = null
    private var restartJob: Job? = null
    private var restartAttempts = 0
    private var readEnd: ParcelFileDescriptor? = null

    @Volatile
    private var wanted = false

    /** Whether a logcat stream is currently held; the UI uses it to show the capture state. */
    @Volatile
    var isCollecting = false
        private set

    /** Applies [config]; capture is started when it is not running and stopped when it is disabled. */
    fun start(config: LogCollectConfig) {
        session.configure(config)
        try {
            session.resize(config.bufferMegabytes * BYTES_PER_MEGABYTE)
        } catch (failure: IOException) {
            listener.onCollectorError("调整日志缓冲大小失败：${failure.describe()}")
        }
        wanted = config.enabled
        if (config.enabled) ensureCapture(resetBackoff = true) else cancelCapture()
        listener.onCollectorChanged()
    }

    /** Ends capture and its open events. */
    fun stop() {
        wanted = false
        cancelCapture()
    }

    /** A new daemon starts a stream that the previous one cannot provide; a dead one ends the pipe. */
    fun onDaemonChanged(connected: Boolean) {
        if (connected) ensureCapture(resetBackoff = true) else cancelCapture()
    }

    /** Triggers an event now. Throws when capture is not running or has not delivered a line yet. */
    fun captureNow() {
        check(isCollecting && session.captureNow()) { "日志收集未运行" }
        work.trySend(Unit)
        listener.onCollectorChanged()
    }

    private fun ensureCapture(resetBackoff: Boolean = false) {
        if (!DaemonRegistry.isConnected()) return
        synchronized(lock) {
            if (!wanted || captureJob?.isActive == true) return
            if (resetBackoff) restartAttempts = 0
            captureJob = scope.launch(Dispatchers.IO) { streamLock.withLock { runCapture() } }
        }
    }

    private fun cancelCapture() {
        val job: Job?
        val read: ParcelFileDescriptor?
        synchronized(lock) {
            job = captureJob
            captureJob = null
            read = readEnd
            readEnd = null
            restartJob?.cancel()
            restartJob = null
        }
        job?.cancel()
        read?.let(::closeQuietly)
        // A reader blocked on a quiet pipe only notices the close with the next line.
        if (job != null) Log.i(TAG, "log stream closed")
    }

    /**
     * Schedules one stream restart with exponential backoff while the daemon is still attached. A
     * daemon that detaches ends the stream; its attach edge restarts capture instead.
     */
    private fun scheduleRestart() {
        synchronized(lock) {
            if (!wanted || restartJob?.isActive == true) return
            val delayMs = RESTART_MIN_MS shl restartAttempts.coerceAtMost(MAX_BACKOFF_SHIFT)
            restartAttempts += 1
            restartJob = scope.launch(Dispatchers.IO) {
                delay(delayMs)
                ensureCapture()
            }
        }
    }

    private suspend fun runCapture() {
        var failure: String? = null
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            val read = pipe[0]
            val completion = StreamCompletion("logcat")
            synchronized(lock) { readEnd = read }
            try {
                daemon.startLogcatStream(pipe[1], completion)
            } catch (error: Exception) {
                closeQuietly(read)
                throw error
            }
            coroutineScope {
                val worker = launch { runWorker() }
                try {
                    read(read)
                } finally {
                    worker.cancel()
                }
            }
            completion.await()
            if (currentCoroutineContext().isActive) failure = "日志流已结束"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (currentCoroutineContext().isActive) failure = "日志采集失败：${error.describe()}"
        } finally {
            isCollecting = false
            try {
                session.end()
            } catch (error: IOException) {
                listener.onCollectorError("保存日志失败：${error.describe()}")
            }
            listener.onCollectorChanged()
        }
        if (failure == null || !wanted) return
        synchronized(lock) {
            captureJob = null
            readEnd = null
        }
        if (DaemonRegistry.isConnected()) {
            Log.w(TAG, "$failure; restarting the log stream")
            scheduleRestart()
        } else {
            listener.onCollectorError(failure)
        }
    }

    /** Feeds the session: first everything the system buffer held, then line by line. */
    private suspend fun read(read: ParcelFileDescriptor) {
        val openedAt = System.currentTimeMillis()
        val bootTime = openedAt - SystemClock.elapsedRealtime()
        // The marker ends the backlog even when the wall clock is set back or nothing else logs.
        val marker = "log stream opened $openedAt"
        Log.i(TAG, marker)
        val parser = LogcatParser()
        var backlog: ArrayList<LogRecord>? = ArrayList()
        ParcelFileDescriptor.AutoCloseInputStream(read).bufferedReader().use { reader ->
            while (currentCoroutineContext().isActive) {
                val record = parser.parse(reader.readLine() ?: break) ?: continue
                val pending = backlog
                if (pending == null) {
                    if (session.onLine(record)) {
                        work.trySend(Unit)
                        listener.onCollectorChanged()
                    }
                    continue
                }
                pending += record
                val complete =
                    record.time > openedAt || record.text.endsWith(marker) || pending.size >= MAX_BACKLOG
                if (!complete) continue
                backlog = null
                session.begin(pending, bootTime)
                synchronized(lock) { restartAttempts = 0 }
                isCollecting = true
                work.trySend(Unit)
                listener.onCollectorChanged()
            }
        }
    }

    private suspend fun runWorker() {
        var kernelReadAt = 0L
        while (currentCoroutineContext().isActive) {
            val wait = if (session.isRecording) PERSIST_MS else IDLE_MS
            val triggered = withTimeoutOrNull(wait) { work.receive() } != null
            clock.sample(SystemClock.uptimeMillis(), SystemClock.elapsedRealtime(), System.currentTimeMillis())
            try {
                for (request in session.takeDumpRequests()) {
                    val parser = LogcatParser()
                    val dump = snapshot("logcat dump", daemon::startLogcatDump) {
                        it.mapNotNull(parser::parse).toList()
                    } ?: continue
                    session.extend(request, dump)
                }
                val now = SystemClock.uptimeMillis()
                if (triggered || now - kernelReadAt >= KERNEL_MS) {
                    kernelReadAt = now
                    val ranges = session.takeKernelRanges()
                    if (ranges.isNotEmpty()) {
                        val lines = snapshot("dmesg", daemon::startDmesgStream, KernelLines::parse)
                        if (lines != null) session.onKernelLines(ranges, clock.convert(lines))
                    }
                }
                if (session.persist()) listener.onCollectorChanged()
            } catch (failure: IOException) {
                listener.onCollectorError("保存日志失败：${failure.describe()}")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not maintain the log session", failure)
            }
        }
    }

    /** Reads one finite stream and checks the daemon's status after draining the pipe. */
    private suspend fun <T> snapshot(
        source: String,
        start: (ParcelFileDescriptor, IDaemonCallback) -> Unit,
        parse: (Sequence<String>) -> T,
    ): T? = try {
        val pipe = ParcelFileDescriptor.createPipe()
        val completion = StreamCompletion(source)
        val result = ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).bufferedReader().use { reader ->
            start(pipe[1], completion)
            parse(reader.lineSequence())
        }
        completion.await()
        result
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        Log.w(TAG, "could not read $source: ${failure.describe()}")
        null
    }

    private class StreamCompletion(private val source: String) : IDaemonCallback.Stub() {
        private val response = CompletableDeferred<String?>()

        override fun onFrame(frame: String?) {
            response.complete(frame)
        }

        suspend fun await() {
            val encoded = withTimeoutOrNull(STREAM_COMPLETION_TIMEOUT_MS) {
                response.await() ?: throw RpcException(ErrorCode.PROTOCOL, "$source sent no completion frame")
            } ?: throw RpcException(ErrorCode.TIMEOUT, "$source ended without reporting its status")
            val frame = try {
                FrameCodec.decode(encoded)
            } catch (failure: RpcException) {
                throw RpcException(ErrorCode.PROTOCOL, "$source sent an invalid completion frame")
            }
            if (frame is Frame.Failure) {
                throw RpcException(frame.error.code, "$source (${frame.error.code}): ${frame.error.message}")
            }
        }
    }

    private fun closeQuietly(file: ParcelFileDescriptor) {
        try {
            file.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a log pipe: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "LogCollector"
        const val BYTES_PER_MEGABYTE = 1024L * 1024

        /** How often stored lines reach the file while an event is open. */
        const val PERSIST_MS = 1_000L

        /** How often the kernel clock is sampled otherwise. */
        const val IDLE_MS = 5_000L

        /** How often dmesg is read while an event is open, before its small buffer wraps. */
        const val KERNEL_MS = 5_000L
        /** The daemon gives the child five seconds to exit after its output ends. */
        const val STREAM_COMPLETION_TIMEOUT_MS = 7_000L
        const val MAX_BACKLOG = 200_000

        /** The first restart delay after the logcat stream ends; doubles up to the shift cap. */
        const val RESTART_MIN_MS = 1_000L
        const val MAX_BACKOFF_SHIFT = 5
    }
}
