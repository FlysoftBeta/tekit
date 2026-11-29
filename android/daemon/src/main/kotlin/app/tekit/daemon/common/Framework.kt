package app.tekit.daemon.common

import android.content.pm.IPackageDeleteObserver
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.os.Build
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class InstalledPackage(val versionCode: Int, val lastUpdateTime: Long)

/** Calls into system services through hidden binder interfaces, mapping their failures once. */
internal object Framework {
    fun packageUid(packageName: String, userId: Int): Int {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = packageManager()
        val uid = binderCall("look up $packageName") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageUid(packageName, 0L, userId)
            } else {
                manager.getPackageUid(packageName, 0, userId)
            }
        }
        if (uid == -1) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return uid
    }

    fun versionCode(packageName: String, userId: Int): Int {
        return packageInfo(packageName, userId).longVersionCode.toInt()
    }

    /** The installed versionCode and the time of its last install, which a same-version reinstall also moves. */
    fun installedPackage(packageName: String, userId: Int): InstalledPackage {
        val info = packageInfo(packageName, userId)
        return InstalledPackage(info.longVersionCode.toInt(), info.lastUpdateTime)
    }

    /** Deletes a package through PackageManager; the system UID owns DELETE_PACKAGES. */
    fun uninstall(packageName: String, userId: Int) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val result = intArrayOf(-1)
        val latch = CountDownLatch(1)
        val observer = object : IPackageDeleteObserver.Stub() {
            override fun packageDeleted(name: String?, returnCode: Int) {
                result[0] = returnCode
                latch.countDown()
            }
        }
        try {
            packageManager().deletePackageAsUser(packageName, observer, userId, 0)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not uninstall $packageName", failure)
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.INTERNAL, "could not uninstall $packageName: ${failure.message}", failure)
        }
        val finished = try {
            latch.await(UNINSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            throw RpcException(ErrorCode.TIMEOUT, "uninstalling $packageName timed out")
        }
        if (result[0] != DELETE_SUCCEEDED) {
            throw RpcException(ErrorCode.INTERNAL, "PackageManager refused to uninstall $packageName (${result[0]})")
        }
    }

    private fun packageInfo(packageName: String, userId: Int): PackageInfo {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = packageManager()
        val info = binderCall("look up $packageName") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(packageName, 0L, userId)
            } else {
                manager.getPackageInfo(packageName, 0, userId)
            }
        }
        if (info == null) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return info
    }

    /** A dead system service is UNAVAILABLE; a refused call is PERMISSION_DENIED. */
    private inline fun <T> binderCall(what: String, call: () -> T): T = try {
        call()
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "could not $what: ${failure.message}", failure)
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, "could not $what", failure)
    }

    private fun packageManager(): IPackageManager =
        IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw RpcException(ErrorCode.INTERNAL, "package manager is unavailable")

    private const val UNINSTALL_TIMEOUT_SECONDS = 60L
    private const val DELETE_SUCCEEDED = 1
}
