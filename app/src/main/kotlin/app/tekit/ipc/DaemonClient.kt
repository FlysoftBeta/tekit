package app.tekit.ipc

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Method
import app.tekit.protocol.RpcException
import app.tekit.protocol.decodeResult
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The App's only RPC path to tekit-daemon.
 *
 * Generic calls use one oneway AIDL call plus a one-shot callback: [call] serves the plain method
 * table and [callWithFile] and [callWithFiles] serve the descriptor methods. Every failure is
 * converted once, here, into an [RpcException]: a dead binder is DISCONNECTED (possibly executed),
 * no reply within the caller's deadline is TIMEOUT (possibly executed), and a `failure` frame keeps
 * the daemon's error code. The deadline is [TIMEOUT_MS] unless the caller covers a longer method
 * timeout. The typed binder method [openTaskSnapshot] uses a dedicated thread and its own deadline.
 *
 * A descriptor handed to [callWithFile] belongs to this client from the moment of the call: the
 * binder transaction duplicates it for the daemon, so this side closes it after the call whatever
 * the outcome.
 */
internal class DaemonClient(
    private val attachment: () -> DaemonRegistry.Attachment? = DaemonRegistry::attachment,
    private val currentAttachment: () -> DaemonRegistry.Attachment? = DaemonRegistry::attachment,
    private val createCallback: ((String?) -> Unit) -> IDaemonCallback = ::daemonCallback,
) {
    /** One thread for the synchronous snapshot call, so a wedged daemon cannot park an IO pool. */
    private val snapshotExecutor by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "tekit-snapshot").apply { isDaemon = true }
        }
    }

    @Volatile
    private var snapshotStuck = false
    private val noopCallback by lazy { createCallback {} }

    fun isAvailable(): Boolean = activeAttachment() != null

    private fun activeAttachment(): DaemonRegistry.Attachment? =
        attachment()?.takeIf { it === currentAttachment() }

    suspend fun <P, R> call(method: Method<P, R>, params: P, timeoutMs: Long = TIMEOUT_MS): R =
        exchange(method, params, timeoutMs) { service, paramsJson, callback ->
            service.call(method.name, paramsJson, callback)
        }

    suspend fun <P, R> callWithFile(
        method: Method<P, R>,
        params: P,
        file: ParcelFileDescriptor,
        timeoutMs: Long = TIMEOUT_MS,
    ): R =
        try {
            exchange(method, params, timeoutMs) { service, paramsJson, callback ->
                service.callWithFile(method.name, paramsJson, file, callback)
            }
        } finally {
            close(file)
        }

    /** Like [callWithFile] for an ordered descriptor list; every descriptor is closed here. */
    suspend fun <P, R> callWithFiles(
        method: Method<P, R>,
        params: P,
        files: List<ParcelFileDescriptor>,
        timeoutMs: Long = TIMEOUT_MS,
    ): R =
        try {
            exchange(method, params, timeoutMs) { service, paramsJson, callback ->
                service.callWithFiles(method.name, paramsJson, files.toTypedArray(), callback)
            }
        } finally {
            files.forEach(::close)
        }

    /**
     * Hands [sink] to tekit-daemon, which starts `logcat` and writes every line into it until the
     * App closes the read end of the pipe.
     *
     * The binder transaction duplicates the descriptor; this side closes [sink] before returning,
     * as for [callWithFile]. The call is oneway, so it does not wait for the stream to end.
     */
    fun startLogcatStream(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startLogStream(sink, target) }
    }

    /** Hands [sink] to tekit-daemon for one `dmesg -r` snapshot; the stream closes it when done. */
    fun startDmesgStream(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startDmesgStream(sink, target) }
    }

    /** Hands [sink] to tekit-daemon for the whole logcat buffer; the stream closes it when done. */
    fun startLogcatDump(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startLogcatDump(sink, target) }
    }

    private fun startStream(
        sink: ParcelFileDescriptor,
        callback: IDaemonCallback?,
        send: (IDaemonService, IDaemonCallback) -> Unit,
    ) {
        try {
            val session = requireAttachment()
            try {
                requireCurrent(session, ErrorCode.UNAVAILABLE)
                send(session.daemon, callback ?: noopCallback)
                requireCurrent(session, ErrorCode.DISCONNECTED)
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.DISCONNECTED,
                    "tekit-daemon died before a log stream: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not start a log stream: ${failure.describe()}",
                    failure,
                )
            }
        } finally {
            close(sink)
        }
    }

    /**
     * Opens the system's persisted snapshot of task [taskId], or null when there is none.
     *
     * The descriptor travels in the binder transaction, so `IDaemonService.openTaskSnapshot` answers
     * with an encoded frame instead of a callback. The AIDL method has no deadline of its own, so
     * the call runs on one dedicated daemon thread and this side waits at most
     * [SNAPSHOT_TIMEOUT_MS]. A binder call cannot be interrupted, so a call that overruns marks the
     * daemon as wedged and disables snapshot reads for the rest of the process instead of stacking
     * blocked IO threads behind it; the dock then keeps its icon placeholders.
     */
    fun openTaskSnapshot(taskId: Int, generation: Long): ParcelFileDescriptor? {
        if (snapshotStuck) return null
        val session = activeAttachment()?.takeIf { it.generation == generation } ?: return null
        val reply = CompletableFuture<ParcelFileDescriptor?>()
        try {
            snapshotExecutor.execute {
                try {
                    val snapshot = if (!reply.isDone && !snapshotStuck && session === currentAttachment()) {
                        openSnapshot(session.daemon, taskId)
                    } else {
                        null
                    }
                    if (!reply.complete(snapshot)) snapshot?.let(::close)
                } catch (failure: RuntimeException) {
                    reply.completeExceptionally(failure)
                }
            }
        } catch (failure: RejectedExecutionException) {
            Log.w(TAG, "could not queue the snapshot call of task $taskId: ${failure.describe()}")
            return null
        }
        return try {
            val snapshot = reply.get(SNAPSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (session === currentAttachment()) snapshot else {
                snapshot?.let(::close)
                null
            }
        } catch (failure: TimeoutException) {
            snapshotStuck = true
            discardSnapshot(reply)
            Log.w(
                TAG,
                "the snapshot call of task $taskId did not return within $SNAPSHOT_TIMEOUT_MS ms; " +
                    "snapshot reads are disabled for this process",
            )
            null
        } catch (failure: InterruptedException) {
            discardSnapshot(reply)
            Thread.currentThread().interrupt()
            null
        } catch (failure: ExecutionException) {
            Log.w(TAG, "the snapshot call of task $taskId failed: ${failure.cause?.describe()}")
            null
        }
    }

    /** Cancels a queued read and closes a descriptor that arrived as the caller stopped waiting. */
    private fun discardSnapshot(reply: CompletableFuture<ParcelFileDescriptor?>) {
        if (!reply.complete(null)) reply.thenAccept { it?.let(::close) }
    }

    /** The synchronous body; runs on the dedicated snapshot thread, never on a caller thread. */
    private fun openSnapshot(
        service: IDaemonService,
        taskId: Int,
    ): ParcelFileDescriptor? {
        val snapshot = arrayOfNulls<ParcelFileDescriptor>(1)
        try {
            val frame = readSnapshotFrame(service, taskId, snapshot) ?: return null
            return when (frame) {
                is Frame.Response -> snapshot[0].also { snapshot[0] = null }
                is Frame.Failure -> {
                    if (frame.error.code != ErrorCode.NOT_FOUND) {
                        Log.w(TAG, "task $taskId has no snapshot: ${frame.error.code} ${frame.error.message}")
                    }
                    null
                }
            }
        } finally {
            snapshot[0]?.let(::close)
        }
    }

    private fun readSnapshotFrame(
        service: IDaemonService,
        taskId: Int,
        snapshot: Array<ParcelFileDescriptor?>,
    ): Frame? {
        val reply = try {
            service.openTaskSnapshot(taskId, snapshot)
        } catch (failure: RemoteException) {
            Log.w(TAG, "could not open the snapshot of task $taskId: ${failure.describe()}")
            return null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not open the snapshot of task $taskId: ${failure.describe()}", failure)
            return null
        }
        if (reply == null) {
            Log.w(TAG, "tekit-daemon sent a null snapshot frame for task $taskId")
            return null
        }
        return try {
            FrameCodec.decode(reply)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not decode the snapshot frame of task $taskId: ${failure.describe()}")
            null
        }
    }

    private suspend fun <P, R> exchange(
        method: Method<P, R>,
        params: P,
        timeoutMs: Long,
        send: (IDaemonService, String, IDaemonCallback) -> Unit,
    ): R {
        val session = requireAttachment()
        val paramsJson = encodeJson(method.params, params).toString()
        val frame = awaitFrame(session, method.name, timeoutMs) { target, callback ->
            send(target, paramsJson, callback)
        }
        val result = when (frame) {
            is Frame.Response -> method.decodeResult(frame.result)
            is Frame.Failure -> throw RpcException(frame.error.code, frame.error.message)
        }
        requireCurrent(session, ErrorCode.DISCONNECTED)
        return result
    }

    private fun requireAttachment(): DaemonRegistry.Attachment =
        activeAttachment() ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not ready")

    private fun requireCurrent(session: DaemonRegistry.Attachment, code: ErrorCode) {
        if (session !== currentAttachment()) {
            throw RpcException(code, "the daemon attachment has changed")
        }
    }

    /** Waits for the one-shot callback frame on the attachment selected for this call. */
    private suspend fun awaitFrame(
        session: DaemonRegistry.Attachment,
        name: String,
        timeoutMs: Long,
        send: (IDaemonService, IDaemonCallback) -> Unit,
    ): Frame {
        val reply = CompletableDeferred<Frame>()
        val callback = createCallback { frame ->
            if (frame == null) {
                reply.completeExceptionally(
                    RpcException(ErrorCode.PROTOCOL, "tekit-daemon sent a null frame"),
                )
                return@createCallback
            }
            try {
                reply.complete(FrameCodec.decode(frame))
            } catch (failure: Exception) {
                reply.completeExceptionally(failure)
            }
        }
        val service = session.daemon
        val binder = service.asBinder()
        val death = IBinder.DeathRecipient {
            reply.completeExceptionally(
                RpcException(ErrorCode.DISCONNECTED, "tekit-daemon died during $name"),
            )
        }
        try {
            binder.linkToDeath(death, 0)
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.DISCONNECTED,
                "tekit-daemon is already gone before $name",
                failure,
            )
        }
        return try {
            currentCoroutineContext().ensureActive()
            requireCurrent(session, ErrorCode.UNAVAILABLE)
            try {
                send(service, callback)
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.DISCONNECTED,
                    "tekit-daemon died before $name: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not send $name: ${failure.describe()}",
                    failure,
                )
            }
            val frame = try {
                withTimeoutOrNull(timeoutMs) { reply.await() }
                    ?: throw RpcException(
                        ErrorCode.TIMEOUT,
                        "tekit-daemon did not answer $name within $timeoutMs ms",
                    )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                requireCurrent(session, ErrorCode.DISCONNECTED)
                throw failure
            }
            requireCurrent(session, ErrorCode.DISCONNECTED)
            frame
        } finally {
            binder.unlinkToDeath(death, 0)
        }
    }

    private fun close(file: ParcelFileDescriptor) {
        try {
            file.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a call descriptor: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "DaemonClient"
        const val TIMEOUT_MS = 30_000L

        /** The snapshot call returns a descriptor, not its bytes; a healthy daemon answers in ms. */
        const val SNAPSHOT_TIMEOUT_MS = 3_000L
    }
}

internal fun daemonCallback(receive: (String?) -> Unit): IDaemonCallback =
    object : IDaemonCallback.Stub() {
        override fun onFrame(frame: String?) = receive(frame)
    }
