package app.tekit.daemon.common

import android.content.Intent
import android.content.pm.IPackageDeleteObserver2
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Build
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    /**
     * Deletes a package through PackageManager; the system UID owns DELETE_PACKAGES.
     * `VERSION_CODE_HIGHEST` removes whichever version is installed.
     */
    fun uninstall(packageName: String, userId: Int) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val returnCode = AtomicInteger(PENDING)
        val latch = CountDownLatch(1)
        val observer = object : IPackageDeleteObserver2.Stub() {
            override fun onUserActionRequired(intent: Intent) {
                returnCode.compareAndSet(PENDING, AWAITING_USER)
                latch.countDown()
            }

            override fun onPackageDeleted(name: String?, code: Int, message: String?) {
                returnCode.set(code)
                latch.countDown()
            }
        }
        binderCall("uninstall $packageName") {
            packageManager().deletePackageVersioned(
                VersionedPackage(packageName, PackageManager.VERSION_CODE_HIGHEST),
                observer,
                userId,
                0,
            )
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
        when (returnCode.get()) {
            DELETE_SUCCEEDED -> Unit
            AWAITING_USER -> throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the system requires user confirmation to uninstall $packageName",
            )
            else -> throw RpcException(
                ErrorCode.INTERNAL,
                "PackageManager refused to uninstall $packageName (${returnCode.get()})",
            )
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

    /** Placeholders the observer uses before PackageManager reports a real delete return code. */
    private const val PENDING = Int.MIN_VALUE
    private const val AWAITING_USER = Int.MIN_VALUE + 1
}
