package app.tekit

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.LiveFloatOpen
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import app.tekit.protocol.decodeResult
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The App's only RPC path to tekit-daemon: one oneway AIDL call plus a one-shot callback.
 *
 * There is deliberately no synchronous call: [call] serves the plain method table and
 * [callWithFile] and [callWithFiles] serve the descriptor methods. Every failure is converted once,
 * here, into an [RpcException]: a dead binder is DISCONNECTED (possibly executed), no reply within the caller's
 * deadline is TIMEOUT (possibly executed), and a `failure` frame keeps the daemon's error code.
 * The deadline is [TIMEOUT_MS] unless the caller covers a longer method timeout.
 *
 * A descriptor handed to [callWithFile] belongs to this client from the moment of the call: the
 * binder transaction duplicates it for the daemon, so this side closes it after the call whatever
 * the outcome.
 */
class DaemonClient(
    private val daemon: () -> IDaemonService? = DaemonRegistry::daemon,
) {
    /** One thread for the synchronous snapshot call, so a wedged daemon cannot park an IO pool. */
    private val snapshotExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-snapshot").apply { isDaemon = true }
    }

    @Volatile
    private var snapshotStuck = false

    suspend fun <P, R> call(
        method: Method<P, R>,
        params: P,
        timeoutMs: Long = TIMEOUT_MS,
        expectedDaemon: IDaemonService? = null,
    ): R =
        exchange(method, params, timeoutMs, expectedDaemon) { service, paramsJson, callback ->
            service.call(method.name, paramsJson, callback)
        }

    suspend fun <P, R> callWithFile(
        method: Method<P, R>,
        params: P,
        file: ParcelFileDescriptor,
        timeoutMs: Long = TIMEOUT_MS,
        expectedDaemon: IDaemonService? = null,
    ): R =
        try {
            exchange(method, params, timeoutMs, expectedDaemon) { service, paramsJson, callback ->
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
            val service = daemon()
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
            try {
                send(service, callback ?: NOOP_CALLBACK)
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

    /** The system's recent tasks of user 0, most recent first. */
    suspend fun recentTasks(): RecentTasks = call(Methods.TasksRecent, Unit)

    /** Brings a recent task to the front the way the system recents screen does. */
    suspend fun taskStart(taskId: Int) = call(Methods.TasksStart, TaskParams(taskId))

    suspend fun dockSplitStart(params: app.tekit.protocol.DockSplitStart) = call(Methods.DockSplitStart, params)

    suspend fun dockSplitPick(params: app.tekit.protocol.DockSplitPick) = call(Methods.DockSplitPick, params)

    suspend fun dockSplitCancel(taskId: Int) = call(Methods.DockSplitCancel, TaskParams(taskId))

    suspend fun openFloatingDisplay(params: LiveFloatOpen, surface: Surface, owner: IBinder) =
        exchange(Methods.DockDisplayOpen, params, TIMEOUT_MS) { service, json, callback ->
            service.openFloatingDisplay(json, surface, owner, callback)
        }

    suspend fun configureFloatingDisplay(owner: IBinder, surface: Surface?, width: Int, height: Int, densityDpi: Int) =
        exchange(Methods.DockDisplayConfigure, Unit, TIMEOUT_MS) { service, _, callback ->
            service.configureFloatingDisplay(owner, surface, width, height, densityDpi, callback)
        }

    suspend fun returnFloatingDisplayToBackground(owner: IBinder) =
        exchange(Methods.DockDisplayDismiss, Unit, TIMEOUT_MS) { service, _, callback ->
            service.returnFloatingDisplayToBackground(owner, callback)
        }

    suspend fun closeLiveFloat(owner: IBinder) = exchange(Methods.DockLiveClose, Unit, TIMEOUT_MS) { service, _, callback ->
        service.closeLiveFloat(owner, callback)
    }

    fun forwardLiveFloatTouch(owner: IBinder, event: MotionEvent) {
        try {
            daemon()?.forwardLiveFloatTouch(owner, event)
        } catch (failure: RemoteException) {
            Log.w(TAG, "Could not forward floating display input", failure)
        }
    }

    fun updateFloatingTapRegion(owner: IBinder, session: IBinder, window: IBinder,
                                left: Int, top: Int, width: Int, height: Int): Boolean {
        val service = daemon() ?: return false
        return try {
            service.updateFloatingTapRegion(owner, session, window, left, top, width, height)
            true
        } catch (failure: RemoteException) {
            Log.w(TAG, "Could not update the floating task's touch region", failure)
            false
        }
    }

    suspend fun dockFollowFocus(position: app.tekit.protocol.DockPanePosition): Boolean =
        call(Methods.DockFollowFocus, position)

    /** Removes a recent task (and finishes its activities) like swiping its card away; idempotent. */
    suspend fun taskRemove(taskId: Int) = call(Methods.TasksRemove, TaskParams(taskId))

    /** The foreground switches of user 0 from [since] on, skipping [ignoredActivities]. */
    suspend fun foregroundSwitches(since: Long, ignoredActivities: List<String>): ForegroundSwitches =
        call(Methods.UsageForeground, ForegroundSwitchesParams(since, ignoredActivities))

    /**
     * Opens the system's persisted snapshot of task [taskId], or null when there is none.
     *
     * This is the one synchronous call: the descriptor travels in the binder transaction, so
     * `IDaemonService.openTaskSnapshot` answers with an encoded frame instead of a callback. The AIDL
     * method has no deadline of its own, so the call runs on one dedicated daemon thread and this
     * side waits at most [SNAPSHOT_TIMEOUT_MS]. A binder call cannot be interrupted, so a call that
     * overruns marks the daemon as wedged and disables snapshot reads for the rest of the process
     * instead of stacking blocked IO threads behind it; the dock then keeps its icon placeholders.
     */
    fun openTaskSnapshot(taskId: Int): ParcelFileDescriptor? {
        if (snapshotStuck) return null
        val service = daemon() ?: return null
        val call = try {
            snapshotExecutor.submit(Callable { openSnapshot(service, taskId) })
        } catch (failure: RejectedExecutionException) {
            Log.w(TAG, "could not queue the snapshot call of task $taskId: ${failure.describe()}")
            return null
        }
        return try {
            call.get(SNAPSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            snapshotStuck = true
            Log.w(
                TAG,
                "the snapshot call of task $taskId did not return within $SNAPSHOT_TIMEOUT_MS ms; " +
                    "snapshot reads are disabled for this process",
            )
            null
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (failure: ExecutionException) {
            Log.w(TAG, "the snapshot call of task $taskId failed: ${failure.cause?.describe()}")
            null
        }
    }

    /** The synchronous body; runs on the dedicated snapshot thread, never on a caller thread. */
    private fun openSnapshot(
        service: IDaemonService,
        taskId: Int,
    ): ParcelFileDescriptor? {
        val snapshot = arrayOfNulls<ParcelFileDescriptor>(1)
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
        val frame = try {
            FrameCodec.decode(reply)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not decode the snapshot frame of task $taskId: ${failure.describe()}")
            return null
        }
        return when (frame) {
            is Frame.Response -> snapshot[0]
            is Frame.Failure -> {
                if (frame.error.code != ErrorCode.NOT_FOUND) {
                    Log.w(TAG, "task $taskId has no snapshot: ${frame.error.code} ${frame.error.message}")
                }
                null
            }
        }
    }

    private suspend fun <P, R> exchange(
        method: Method<P, R>,
        params: P,
        timeoutMs: Long,
        expectedDaemon: IDaemonService? = null,
        send: (IDaemonService, String, IDaemonCallback) -> Unit,
    ): R {
        val service = daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        val binder = service.asBinder()
        if (expectedDaemon != null && binder != expectedDaemon.asBinder()) {
            throw RpcException(ErrorCode.DISCONNECTED, "the requesting daemon was replaced")
        }
        currentCoroutineContext().ensureActive()
        val reply = CompletableDeferred<Frame>()
        val callback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) {
                if (frame == null) {
                    reply.completeExceptionally(
                        RpcException(ErrorCode.PROTOCOL, "tekit-daemon sent a null frame"),
                    )
                    return
                }
                try {
                    reply.complete(FrameCodec.decode(frame))
                } catch (failure: Exception) {
                    reply.completeExceptionally(failure)
                }
            }
        }
        val death = IBinder.DeathRecipient {
            reply.completeExceptionally(
                RpcException(ErrorCode.DISCONNECTED, "tekit-daemon died during ${method.name}"),
            )
        }
        try {
            binder.linkToDeath(death, 0)
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.DISCONNECTED,
                "tekit-daemon is already gone before ${method.name}",
                failure,
            )
        }
        return try {
            val paramsJson = encodeJson(method.params, params).toString()
            currentCoroutineContext().ensureActive()
            try {
                send(service, paramsJson, callback)
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.DISCONNECTED,
                    "tekit-daemon died before ${method.name}: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not send ${method.name}: ${failure.describe()}",
                    failure,
                )
            }
            val frame = withTimeoutOrNull(timeoutMs) { reply.await() }
                ?: throw RpcException(
                    ErrorCode.TIMEOUT,
                    "tekit-daemon did not answer ${method.name} within $timeoutMs ms",
                )
            when (frame) {
                is Frame.Response -> method.decodeResult(frame.result)
                is Frame.Failure -> throw RpcException(frame.error.code, frame.error.message)
            }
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

    internal companion object {
        private const val TAG = "DaemonClient"
        const val TIMEOUT_MS = 30_000L

        /** The snapshot call returns a descriptor, not its bytes; a healthy daemon answers in ms. */
        private const val SNAPSHOT_TIMEOUT_MS = 3_000L

        /** A stream start always needs a callback; the collector learns about the end from EOF. */
        private val NOOP_CALLBACK: IDaemonCallback by lazy {
            object : IDaemonCallback.Stub() {
                override fun onFrame(frame: String?) = Unit
            }
        }
    }
}
