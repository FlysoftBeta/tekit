package app.tekit

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.ISystemdService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.SystemdStatus
import app.tekit.protocol.decodeResult
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

sealed interface Connection {
    data object Disconnected : Connection
    data class Connected(val service: ISystemdService) : Connection
}

/** The Binder link to teksystemd plus the status snapshot its poll keeps fresh. */
data class SystemdState(val connection: Connection, val status: SystemdStatus?) {
    val connected: Boolean get() = connection is Connection.Connected
}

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
    private var current: Attachment? = null
    private var polling: Job? = null

    fun attach(service: ISystemdService) {
        val attachment = Attachment(service)
        synchronized(lock) {
            val previous = current
            current = null
            polling?.cancel()
            polling = null
            mutableState.value = disconnected
            previous?.unlink()
            try {
                attachment.binder.linkToDeath(attachment, 0)
            } catch (error: RemoteException) {
                if (current === attachment) current = null
                Log.w(TAG, "The daemon binder is already dead", error)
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
        result(attached()) { it.openTaskSnapshot(taskId, snapshot) }
        snapshot[0] ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no snapshot")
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

    private fun <P, R> callOn(attachment: Attachment, method: Method<P, R>, params: P): R {
        val paramsJson = encodeJson(method.params, params).toString()
        return method.decodeResult(result(attachment) { it.call(method.name, paramsJson) })
    }

    private inline fun result(attachment: Attachment, call: (ISystemdService) -> String?): JsonElement {
        val reply = try {
            call(attachment.connection.service)
        } catch (error: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "Daemon Binder call failed: ${error.describe()}", error)
        } ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no reply")
        return when (val frame = FrameCodec.decode(reply)) {
            is Frame.Response -> frame.result
            is Frame.Failure -> throw RpcException.of(frame.error)
        }
    }

    private class Attachment(service: ISystemdService) : IBinder.DeathRecipient {
        val binder: IBinder = service.asBinder()
        val connection = Connection.Connected(service)

        override fun binderDied() {
            synchronized(lock) {
                if (current === this) {
                    current = null
                    polling?.cancel()
                    polling = null
                    mutableState.value = disconnected
                }
            }
        }

        fun unlink() {
            try {
                binder.unlinkToDeath(this, 0)
            } catch (_: IllegalArgumentException) {
                // Already dead; nothing is registered any more.
            }
        }
    }
}
