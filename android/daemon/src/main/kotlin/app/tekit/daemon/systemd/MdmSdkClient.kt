package app.tekit.daemon.systemd

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Calls `IMdmInterface.silentInstall` on the OEM mdmservice service. The service is exported and
 * permission-free, so a uid-1000 daemon binds it directly; the call itself is async on the OEM side.
 */
internal class MdmSdkClient(private val system: SystemContext) {
    suspend fun silentInstall(apkPath: String): Unit = withContext(Dispatchers.IO) {
        val bound = bind()
        try {
            transactInstall(bound.binder, apkPath)
        } finally {
            system.unbindService(bound.connection)
        }
    }

    private data class Bound(val connection: ServiceConnection, val binder: IBinder)

    private suspend fun bind(): Bound {
        val connected = CompletableDeferred<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    connected.completeExceptionally(
                        RpcException(ErrorCode.UNAVAILABLE, "MDM SDK service returned no binder"),
                    )
                } else {
                    connected.complete(service)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                connected.completeExceptionally(RpcException(ErrorCode.DISCONNECTED, "MDM SDK service disconnected"))
            }
        }
        val intent = Intent().setComponent(component())
        val accepted = try {
            system.bindService(intent, connection)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not bind the MDM SDK service: ${failure.message}", failure)
        }
        if (!accepted) {
            throw RpcException(ErrorCode.UNAVAILABLE, "could not bind ${Endpoints.MDM_SDK_SERVICE}")
        }
        val binder = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
        if (binder == null) {
            system.unbindService(connection)
            throw RpcException(ErrorCode.TIMEOUT, "binding the MDM SDK service timed out")
        }
        return Bound(connection, binder)
    }

    private fun transactInstall(binder: IBinder, apkPath: String) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Endpoints.MDM_SDK_INTERFACE)
            data.writeString(apkPath)
            val handled = binder.transact(Endpoints.MDM_SDK_SILENT_INSTALL_TRANSACTION, data, reply, 0)
            if (!handled) {
                throw RpcException(ErrorCode.UNAVAILABLE, "IMdmInterface.silentInstall is not implemented")
            }
            reply.readException()
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "silentInstall failed: ${failure.message}", failure)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun component(): ComponentName {
        val parts = Endpoints.MDM_SDK_SERVICE.split('/')
        return ComponentName(parts[0], parts[1])
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 10_000L
    }
}
