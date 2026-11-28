package app.tekit.daemon.common

import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.os.Build
import android.os.ServiceManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Calls into system services through hidden binder interfaces, mapping their failures once. */
internal object Framework {
    fun packageUid(packageName: String, userId: Int): Int {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = packageManager()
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

    fun versionCode(packageName: String, userId: Int): Int {
        val info = packageInfo(packageName, userId)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
    }

    private fun packageInfo(packageName: String, userId: Int): PackageInfo {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = packageManager()
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageInfo(packageName, 0L, userId)
        } else {
            manager.getPackageInfo(packageName, 0, userId)
        }
        if (info == null) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return info
    }

    private fun packageManager(): IPackageManager =
        IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw RpcException(ErrorCode.INTERNAL, "package manager is unavailable")
}
