package app.tekit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.system.Os
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * App-driven MDM install and uninstall. The App downloads the APK itself and hands a readable path
 * to the exported mdmservice IMdmInterface, so no `am` or root command is involved.
 */
internal class MdmInstaller(private val context: Context) {
    private data class Bound(val connection: ServiceConnection, val binder: IBinder)

    suspend fun install(apk: File, md5: String) = withContext(Dispatchers.IO) {
        val publicApk = publish(apk, md5)
        transact { binder -> transactSilentInstall(binder, publicApk.absolutePath) }
    }

    suspend fun uninstall(packageName: String) = withContext(Dispatchers.IO) {
        transact { binder -> transactSilentUninstall(binder, packageName) }
    }

    /** Refreshes the ROM app whitelist after both MDM databases have been written. */
    fun refreshWhitelist() {
        val intent = Intent(Endpoints.ACTION_REFRESH_SERVICE_DATA)
            .setComponent(ComponentName(Endpoints.MDM_SERVICE_PACKAGE, REFRESH_RECEIVER_CLASS))
            .putExtra("isOnlyWhiteList", true)
            .putExtra("syncApplist", 1)
            .putExtra("serviceSyncWhiteUrl", true)
        context.sendBroadcast(intent)
    }

    private suspend fun transact(block: (IBinder) -> Unit) {
        val bound = bind()
        try {
            block(bound.binder)
        } finally {
            try {
                context.unbindService(bound.connection)
            } catch (failure: RuntimeException) {
                // The remote process may already be gone.
            }
        }
    }

    private fun publish(apk: File, md5: String): File = try {
        publishInternal(apk, md5)
    } catch (failure: RpcException) {
        throw failure
    } catch (failure: Exception) {
        throw RpcException(ErrorCode.IO_ERROR, "无法公开 APK: ${failure.message}", failure)
    }

    private fun publishInternal(apk: File, md5: String): File {
        val directory = File(PUBLIC_APK_DIR)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, "无法创建 ${directory.absolutePath}")
        }
        val target = File(directory, "$md5.apk")
        if (target.isFile && target.length() == apk.length()) {
            try {
                if (md5Hex(target) == md5) {
                    Os.chmod(target.absolutePath, PUBLIC_FILE_MODE)
                    return target
                }
            } catch (failure: Exception) {
                // Re-copy below.
            }
        }
        val temp = File(directory, "$md5.apk.tmp")
        try {
            apk.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            Os.chmod(temp.absolutePath, PUBLIC_FILE_MODE)
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    throw RpcException(ErrorCode.IO_ERROR, "无法写入 ${target.absolutePath}")
                }
            }
        } finally {
            temp.delete()
        }
        return target
    }

    private suspend fun bind(): Bound {
        val connected = CompletableDeferred<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) connected.complete(service) else connected.completeExceptionally(
                    RpcException(ErrorCode.UNAVAILABLE, "MDM service returned no binder"),
                )
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                connected.completeExceptionally(RpcException(ErrorCode.DISCONNECTED, "MDM service disconnected"))
            }
        }
        val intent = Intent().setComponent(ComponentName(Endpoints.MDM_SERVICE_PACKAGE, SERVICE_CLASS))
        val bound = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "无法绑定 MDM 服务: ${failure.message}", failure)
        }
        if (!bound) {
            throw RpcException(ErrorCode.UNAVAILABLE, "无法绑定 ${Endpoints.MDM_SERVICE_PACKAGE}/$SERVICE_CLASS")
        }
        val binder = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
        if (binder == null) {
            context.unbindService(connection)
            throw RpcException(ErrorCode.TIMEOUT, "绑定 MDM 服务超时")
        }
        return Bound(connection, binder)
    }

    private fun transactSilentInstall(binder: IBinder, path: String) {
        val reply = transactString(binder, Endpoints.MDM_SDK_SILENT_INSTALL_TRANSACTION, path, "silentInstall")
        reply.recycle()
    }

    private fun transactSilentUninstall(binder: IBinder, packageName: String) {
        val reply = transactString(binder, Endpoints.MDM_SDK_SILENT_UNINSTALL_TRANSACTION, packageName, "silentUninstall")
        reply.recycle()
    }

    private fun transactString(binder: IBinder, code: Int, argument: String, operation: String): Parcel {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Endpoints.MDM_SDK_INTERFACE)
            data.writeString(argument)
            if (!binder.transact(code, data, reply, 0)) {
                throw RpcException(ErrorCode.UNAVAILABLE, "MDM $operation 不可用")
            }
            reply.readException()
            return reply
        } catch (failure: RpcException) {
            reply.recycle()
            throw failure
        } catch (failure: RuntimeException) {
            reply.recycle()
            throw RpcException(ErrorCode.INTERNAL, "MDM $operation 失败: ${failure.message}", failure)
        } finally {
            data.recycle()
        }
    }

    private companion object {
        const val SERVICE_CLASS = "com.iflytek.mdmservice.service.MdmSdkService"
        const val REFRESH_RECEIVER_CLASS = "com.iflytek.mdmservice.receiver.MdmRefeshServiceData"
        const val PUBLIC_APK_DIR = Endpoints.TEKIT_DIR + "/apk"
        const val PUBLIC_FILE_MODE = 420
        val BIND_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(10)
    }
}
