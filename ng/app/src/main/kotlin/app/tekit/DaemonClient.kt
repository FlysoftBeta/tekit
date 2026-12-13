package app.tekit

import android.os.IBinder
import android.os.RemoteException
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The App's only RPC path to teksystemd: one oneway AIDL call plus a one-shot callback.
 *
 * There is deliberately no synchronous call and no file method; callers use [call] for the plain
 * method table. Every failure is converted once, here, into an [RpcException]: a dead binder is
 * DISCONNECTED (possibly executed), no reply within [TIMEOUT_MS] is TIMEOUT (possibly executed),
 * and a `failure` frame keeps the daemon's error code.
 */
class DaemonClient(
    private val daemon: () -> IDaemonService? = DaemonRegistry::daemon,
) {
    suspend fun <P, R> call(method: Method<P, R>, params: P): R {
        val service = daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "teksystemd is not connected")
        val reply = CompletableDeferred<Frame>()
        val callback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) {
                if (frame == null) {
                    reply.completeExceptionally(
                        RpcException(ErrorCode.PROTOCOL, "teksystemd sent a null frame"),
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
                RpcException(ErrorCode.DISCONNECTED, "teksystemd died during ${method.name}"),
            )
        }
        try {
            binder.linkToDeath(death, 0)
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.DISCONNECTED,
                "teksystemd is already gone before ${method.name}",
                failure,
            )
        }
        return try {
            val paramsJson = encodeJson(method.params, params).toString()
            try {
                service.call(method.name, paramsJson, callback)
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.DISCONNECTED,
                    "teksystemd died before ${method.name}: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not send ${method.name}: ${failure.describe()}",
                    failure,
                )
            }
            val frame = withTimeoutOrNull(TIMEOUT_MS) { reply.await() }
                ?: throw RpcException(
                    ErrorCode.TIMEOUT,
                    "teksystemd did not answer ${method.name} within $TIMEOUT_MS ms",
                )
            when (frame) {
                is Frame.Response -> method.decodeResult(frame.result)
                is Frame.Failure -> throw RpcException(frame.error.code, frame.error.message)
            }
        } finally {
            binder.unlinkToDeath(death, 0)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}
