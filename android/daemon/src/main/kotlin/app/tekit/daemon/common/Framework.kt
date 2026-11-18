package app.tekit.daemon.common

import android.content.pm.IPackageManager
import android.os.Build
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Calls into system services through hidden binder interfaces, mapping their failures once. */
internal object Framework {
    fun packageUid(packageName: String, userId: Int): Int {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw RpcException(ErrorCode.INTERNAL, "package manager is unavailable")
        val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageUid(packageName, 0L, userId)
        } else {
            manager.getPackageUid(packageName, 0, userId)
        }
        if (uid == -1) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return uid
    }

    inline fun <T> call(message: String, action: () -> T): T = try {
        action()
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, failure.message ?: failure.toString(), failure)
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.INTERNAL, message, failure)
    }
}
