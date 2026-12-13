package app.tekit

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
    }
}
