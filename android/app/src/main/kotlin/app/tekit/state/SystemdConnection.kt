package app.tekit.state

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.BridgeProvider
import app.tekit.bridge.ISystemdCallback
import app.tekit.bridge.ISystemdService
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.LogOpenParams
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.SystemdStatus
import app.tekit.protocol.UpdateFileParams
import app.tekit.protocol.decodeResult
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

sealed interface Connection {
    data object Disconnected : Connection

    /**
     * [instance] numbers the attach: every [SystemdConnection.attach] gets the next one, so a new
     * teksystemd (self-update handover attaches before the old one exits) is a different connection
     * even when the state never visibly passed through [Disconnected].
     */
    data class Connected(val service: ISystemdService, val instance: Long) : Connection
}

/** The Binder link to teksystemd plus the status snapshot its poll keeps fresh. */
data class SystemdState(val connection: Connection, val status: SystemdStatus?) {
    val connected: Boolean get() = connection is Connection.Connected
}

/**
 * The attach number of each connected teksystemd instance; null while disconnected. Consumers that
 * redo work per connection collect this instead of [SystemdState.connected], which a handover
 * from one instance to the next never changes.
 */
internal fun Flow<SystemdState>.connectedInstances(): Flow<Long?> =
    map { (it.connection as? Connection.Connected)?.instance }.distinctUntilChanged()

/**
 * teksystemd attaches its [ISystemdService] through [BridgeProvider]; the App can only talk to it
 * while attached. The daemon owns the truth, so a poll every five seconds keeps [SystemdState]
 * fresh; a dying binder drops the link and a new attach replaces it.
 */
object SystemdConnection {
    private const val TAG = "SystemdConnection"
    private const val STATUS_POLL_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disconnected = SystemdState(Connection.Disconnected, null)
    private val mutableState = MutableStateFlow(disconnected)
    val state: StateFlow<SystemdState> = mutableState.asStateFlow()

    private val lock = Any()
    private val attachCount = AtomicLong()
    private var current: Attachment? = null
    private var polling: Job? = null

    fun attach(service: ISystemdService) = attach(service, PendingReplies())

    internal fun attach(service: ISystemdService, replies: PendingReplies) {
        val attachment = Attachment(service, attachCount.incrementAndGet(), replies)
        synchronized(lock) {
            // The replaced attachment stays linked: its death must still fail the calls that wait on
            // its instance. It no longer touches the state, which only follows `current`.
            current = null
            polling?.cancel()
            polling = null
            mutableState.value = disconnected
            try {
                attachment.binder.linkToDeath(attachment, 0)
            } catch (error: RemoteException) {
                if (current === attachment) current = null
                Log.w(TAG, "The daemon binder is already dead", error)
                attachment.replies.close()
                return
            }
            current = attachment
            mutableState.value = SystemdState(attachment.connection, null)
            polling = scope.launch { pollStatus(attachment) }
        }
    }

    suspend fun <P, R> call(method: Method<P, R>, params: P): R = withContext(Dispatchers.IO) {
        callOn(attached(), method, params)
    }

    /** The system's snapshot file of a task; the caller closes it. */
    suspend fun openTaskSnapshot(taskId: Int): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        val snapshot = arrayOfNulls<ParcelFileDescriptor>(1)
        val service = attached().connection.service
        val reply = try {
            service.openTaskSnapshot(taskId, snapshot)
        } catch (error: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "Daemon Binder call failed: ${error.describe()}", error)
        } ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no reply")
        resultOf(reply)
        snapshot[0] ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no snapshot")
    }

    /** One file of a log item; the caller closes it. */
    suspend fun logOpen(params: LogOpenParams): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        val file = arrayOfNulls<ParcelFileDescriptor>(1)
        val service = attached().connection.service
        val reply = try {
            service.logOpen(encodeJson(Methods.SystemdLogOpen.params, params).toString(), file)
        } catch (error: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "Daemon Binder call failed: ${error.describe()}", error)
        } ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no reply")
        resultOf(reply)
        file[0] ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no log file")
    }

    /** The changes the gzip application list [compressed] would make; nothing is written. */
    suspend fun appListPlan(compressed: ByteArray): AppListPlan = withContext(Dispatchers.IO) {
        val attachment = attached()
        withList(compressed) { list ->
            Methods.SystemdAppListPlan.decodeResult(result(attachment) { service, callback -> service.appListPlan(list, callback) })
        }
    }

    /** Applies the [selected] changes of the gzip application list [compressed]. */
    suspend fun appListApply(compressed: ByteArray, selected: AppListApply): AppListSyncResult =
        withContext(Dispatchers.IO) {
            val attachment = attached()
            val paramsJson = encodeJson(Methods.SystemdAppListApply.params, selected).toString()
            withList(compressed) { list ->
                Methods.SystemdAppListApply.decodeResult(result(attachment) { service, callback -> service.appListApply(list, paramsJson, callback) })
            }
        }

    /** Writes [file] whole as the update file [name] of the open self-update upload. */
    suspend fun updateWrite(name: String, file: File) = withContext(Dispatchers.IO) {
        val attachment = attached()
        val params = UpdateFileParams(name, file.length())
        val paramsJson = encodeJson(Methods.SystemdUpdateWrite.params, params).toString()
        val descriptor = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (error: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "Could not open ${file.name}: ${error.describe()}", error)
        }
        descriptor.use {
            Methods.SystemdUpdateWrite.decodeResult(result(attachment) { service, callback -> service.updateWrite(paramsJson, it, callback) })
        }
    }

    /**
     * Streams [compressed] to the daemon through a pipe for the duration of [call]; a pipe holds far
     * less than the list, so a writer feeds it while the daemon reads. The daemon's reply decides the
     * outcome; the writer only fails when the daemon stopped reading.
     */
    private suspend fun <T> withList(compressed: ByteArray, call: suspend (ParcelFileDescriptor) -> T): T = coroutineScope {
        val (reader, writer) = try {
            ParcelFileDescriptor.createPipe().let { it[0] to it[1] }
        } catch (error: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "Could not create a pipe: ${error.describe()}", error)
        }
        val writing = launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writer).use { it.write(compressed) }
            } catch (error: IOException) {
                Log.w(TAG, "The daemon stopped reading the list: ${error.describe()}")
            }
        }
        try {
            call(reader)
        } finally {
            reader.close()
            writing.join()
        }
    }

    private fun attached(): Attachment = synchronized(lock) { current }
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "Daemon is not connected")

    private suspend fun pollStatus(attachment: Attachment) {
        while (currentCoroutineContext().isActive) {
            if (synchronized(lock) { current !== attachment }) return
            try {
                val status = callOn(attachment, Methods.SystemdStatus, Unit)
                synchronized(lock) {
                    if (current === attachment) mutableState.update { it.copy(status = status) }
                }
            } catch (error: RpcException) {
                if (error.code == ErrorCode.DISCONNECTED || error.code == ErrorCode.UNAVAILABLE) {
                    synchronized(lock) {
                        if (current === attachment) mutableState.update { it.copy(status = null) }
                    }
                } else {
                    Log.w(TAG, "Could not poll the daemon status", error)
                }
            }
            delay(STATUS_POLL_MS)
        }
    }

    private suspend fun <P, R> callOn(attachment: Attachment, method: Method<P, R>, params: P): R {
        val paramsJson = encodeJson(method.params, params).toString()
        return method.decodeResult(result(attachment) { service, callback -> service.callAsync(method.name, paramsJson, callback) })
    }

    /** Sends one asynchronous request through [send] and waits for its frame. */
    private suspend fun result(attachment: Attachment, send: (ISystemdService, ISystemdCallback) -> Unit): JsonElement {
        return resultOf(attachment.replies.await { callback -> send(attachment.connection.service, callback) })
    }

    private fun resultOf(reply: String): JsonElement = when (val frame = FrameCodec.decode(reply)) {
        is Frame.Response -> frame.result
        is Frame.Failure -> throw RpcException.of(frame.error)
    }

    private class Attachment(service: ISystemdService, instance: Long, val replies: PendingReplies) : IBinder.DeathRecipient {
        val binder: IBinder = service.asBinder()
        val connection = Connection.Connected(service, instance)

        override fun binderDied() {
            replies.close()
            synchronized(lock) {
                if (current === this) {
                    current = null
                    polling?.cancel()
                    polling = null
                    mutableState.value = disconnected
                }
            }
        }
    }
}
