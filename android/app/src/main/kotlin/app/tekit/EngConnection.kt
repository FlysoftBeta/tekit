package app.tekit

import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IEngListener
import app.tekit.bridge.IEngService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Events
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Method
import app.tekit.protocol.RpcException
import app.tekit.protocol.TopologySnapshot
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodePayload
import app.tekit.protocol.decodeResult
import app.tekit.protocol.encodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

sealed interface Connection {
    data object Disconnected : Connection
    data class Connected(val service: IEngService) : Connection
}

data class EngState(val connection: Connection, val topology: TopologySnapshot?)

object EngConnection {
    private const val TAG = "EngConnection"
    private val disconnected = EngState(Connection.Disconnected, null)
    private val mutableState = MutableStateFlow(disconnected)
    val state: StateFlow<EngState> = mutableState.asStateFlow()

    private val attachLock = Any()
    private val stateLock = Any()
    private var current: Attachment? = null

    fun attach(service: IEngService) {
        synchronized(attachLock) {
            val attachment = Attachment(service)
            try {
                synchronized(stateLock) {
                    val previous = current
                    current = null
                    mutableState.value = disconnected
                    previous?.unlink()
                    attachment.binder.linkToDeath(attachment, 0)
                    current = attachment
                }
                service.setListener(attachment.listener)
                synchronized(stateLock) {
                    if (current === attachment) {
                        mutableState.value = EngState(attachment.connection, attachment.initialTopology)
                        attachment.initialTopology = null
                    }
                }
            } catch (e: RemoteException) {
                synchronized(stateLock) {
                    if (current === attachment) {
                        current = null
                        attachment.unlink()
                    }
                }
                Log.w(TAG, "Unable to attach to Daemon", e)
            }
        }
    }

    suspend fun <P, R> call(method: Method<P, R>, params: P): R = withContext(Dispatchers.IO) {
        val connection = state.value.connection as? Connection.Connected
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "Daemon is not connected")
        val paramsJson = encodeJson(method.params, params).toString()
        val reply = try {
            connection.service.call(method.name, paramsJson)
        } catch (e: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "Daemon Binder call failed: ${e.message}", e)
        } ?: throw RpcException(ErrorCode.PROTOCOL, "Daemon returned no reply")
        when (val frame = FrameCodec.decode(reply)) {
            is Frame.Response -> method.decodeResult(frame.result)
            is Frame.Failure -> throw RpcException.of(frame.error)
            else -> throw RpcException(ErrorCode.PROTOCOL, "Daemon returned an unexpected frame")
        }
    }

    private class Attachment(service: IEngService) : IBinder.DeathRecipient {
        val binder: IBinder = service.asBinder()
        val connection = Connection.Connected(service)
        var initialTopology: TopologySnapshot? = null

        val listener = object : IEngListener.Stub() {
            override fun onEvent(name: String?, payloadJson: String?) {
                val event = Events.TopologyChanged
                if (name != event.name) return
                val topology = try {
                    val payload = WireJson.json.parseToJsonElement(requireNotNull(payloadJson))
                    event.decodePayload(payload)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Malformed topology event", e)
                    return
                } catch (e: RpcException) {
                    Log.w(TAG, "Malformed topology event", e)
                    return
                }
                synchronized(stateLock) {
                    if (current !== this@Attachment) return
                    if (mutableState.value.connection === connection) {
                        mutableState.value = EngState(connection, topology)
                    } else {
                        // The first event can arrive before setListener returns.
                        initialTopology = topology
                    }
                }
            }
        }

        override fun binderDied() {
            synchronized(stateLock) {
                if (current === this) {
                    current = null
                    mutableState.value = disconnected
                }
            }
        }

        fun unlink() {
            binder.unlinkToDeath(this, 0)
        }
    }
}
