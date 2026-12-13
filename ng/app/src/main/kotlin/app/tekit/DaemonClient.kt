package app.tekit

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The App's only RPC path to tekit-daemon: one oneway AIDL call plus a one-shot callback.
 *
 * There is deliberately no synchronous call: [call] serves the plain method table and
 * [callWithFile] serves the descriptor methods. Every failure is converted once, here, into an
 * [RpcException]: a dead binder is DISCONNECTED (possibly executed), no reply within the caller's
 * deadline is TIMEOUT (possibly executed), and a `failure` frame keeps the daemon's error code.
 * [call] uses [TIMEOUT_MS]; [callWithFile] lets the caller cover a longer method timeout.
 *
 * A descriptor handed to [callWithFile] belongs to this client from the moment of the call: the
 * binder transaction duplicates it for the daemon, so this side closes it after the call whatever
 * the outcome.
 */
class DaemonClient(
    private val daemon: () -> IDaemonService? = DaemonRegistry::daemon,
) {
    suspend fun <P, R> call(method: Method<P, R>, params: P): R =
        exchange(method, params, TIMEOUT_MS) { service, paramsJson, callback ->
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

    /** Hands [sink] to tekit-daemon for one `dmesg` snapshot; the stream closes it when done. */
    fun startDmesgStream(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startDmesgStream(sink, target) }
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

    /** Removes a recent task (and finishes its activities) like swiping its card away; idempotent. */
    suspend fun taskRemove(taskId: Int) = call(Methods.TasksRemove, TaskParams(taskId))

    /** The foreground switches of user 0 from [since] on, skipping [ignoredActivities]. */
    suspend fun foregroundSwitches(since: Long, ignoredActivities: List<String>): ForegroundSwitches =
        call(Methods.UsageForeground, ForegroundSwitchesParams(since, ignoredActivities))

    /**
     * Opens the system's persisted snapshot of task [taskId], or null when there is none.
     *
     * This is the one synchronous call: the descriptor travels in the binder transaction, so
     * `IDaemonService.openTaskSnapshot` answers with an encoded frame instead of a callback.
     * A failure is logged here; the dock falls back to the card's icon.
     */
    fun openTaskSnapshot(taskId: Int): ParcelFileDescriptor? {
        val service = daemon() ?: return null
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
        send: (IDaemonService, String, IDaemonCallback) -> Unit,
    ): R {
        val service = daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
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
        val binder = service.asBinder()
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

    private companion object {
        const val TAG = "DaemonClient"
        const val TIMEOUT_MS = 30_000L

        /** A stream start always needs a callback; the collector learns about the end from EOF. */
        val NOOP_CALLBACK: IDaemonCallback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) = Unit
        }
    }
}
