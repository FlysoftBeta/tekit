package app.tekit.daemon.system

import android.content.ComponentName
import android.content.Intent
import android.content.pm.IPackageDeleteObserver2
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Build
import android.os.RemoteException
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wrapper around the `IPackageManager` binder that the App supplies over the bridge.
 *
 * The daemon must not call `Context.getPackageManager()` or
 * `ServiceManager.getService("package")`: its SELinux domain has no `package` service lookup, so
 * every package query, uninstall and enabled-setting call goes through the supplied binder.
 */
internal class Packages(private val manager: IPackageManager) {
    fun getPackageUid(packageName: String, flags: Int = 0): Int {
        requirePackageName(packageName)
        val uid = binderCall("look up the uid of $packageName") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageUid(packageName, flags.toLong(), Endpoints.USER_ID)
            } else {
                manager.getPackageUid(packageName, flags, Endpoints.USER_ID)
            }
        }
        if (uid == -1) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName is not installed")
        }
        return uid
    }

    fun getPackageInfo(packageName: String, flags: Int = 0): PackageInfo {
        requirePackageName(packageName)
        val info = binderCall("look up $packageName") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(packageName, flags.toLong(), Endpoints.USER_ID)
            } else {
                manager.getPackageInfo(packageName, flags, Endpoints.USER_ID)
            }
        }
        if (info == null) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName is not installed")
        }
        return info
    }

    fun versionCode(packageName: String): Int = getPackageInfo(packageName).longVersionCode.toInt()

    /** Deletes the highest installed version; user confirmation is reported as PERMISSION_DENIED. */
    fun uninstall(packageName: String) {
        requirePackageName(packageName)
        val result = AtomicInteger(PENDING)
        val latch = CountDownLatch(1)
        val observer = object : IPackageDeleteObserver2.Stub() {
            override fun onUserActionRequired(intent: Intent) {
                result.compareAndSet(PENDING, AWAITING_USER)
                latch.countDown()
            }

            override fun onPackageDeleted(packageName: String?, returnCode: Int, message: String?) {
                result.set(returnCode)
                latch.countDown()
            }
        }
        binderCall("uninstall $packageName") {
            manager.deletePackageVersioned(
                VersionedPackage(packageName, PackageManager.VERSION_CODE_HIGHEST),
                observer,
                Endpoints.USER_ID,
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
        when (result.get()) {
            DELETE_SUCCEEDED -> Unit
            AWAITING_USER -> throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the system requires user confirmation to uninstall $packageName",
            )
            else -> throw RpcException(
                ErrorCode.INTERNAL,
                "PackageManager refused to uninstall $packageName (${result.get()})",
            )
        }
    }

    fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int = 0) {
        requirePackageName(packageName)
        binderCall("set $packageName enabled state to $newState") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager.setApplicationEnabledSetting(
                    packageName,
                    newState,
                    flags,
                    Endpoints.USER_ID,
                    CALLING_PACKAGE,
                )
            } else {
                manager.setApplicationEnabledSetting(packageName, newState, flags, Endpoints.USER_ID)
            }
        }
    }

    fun setComponentEnabledSetting(component: ComponentName, newState: Int, flags: Int = 0) {
        binderCall("set $component enabled state to $newState") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager.setComponentEnabledSetting(
                    component,
                    newState,
                    flags,
                    Endpoints.USER_ID,
                    CALLING_PACKAGE,
                )
            } else {
                manager.setComponentEnabledSetting(component, newState, flags, Endpoints.USER_ID)
            }
        }
    }

    fun getApplicationEnabledSetting(packageName: String): Int {
        requirePackageName(packageName)
        return binderCall("read the enabled state of $packageName") {
            manager.getApplicationEnabledSetting(packageName, Endpoints.USER_ID)
        }
    }

    fun getComponentEnabledSetting(component: ComponentName): Int =
        binderCall("read the enabled state of $component") {
            manager.getComponentEnabledSetting(component, Endpoints.USER_ID)
        }

    private fun requirePackageName(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
    }

    private inline fun <T> binderCall(what: String, block: () -> T): T = try {
        block()
    } catch (failure: SecurityException) {
        throw mapFailure(what, failure)
    } catch (failure: RemoteException) {
        throw mapFailure(what, failure)
    } catch (failure: IllegalArgumentException) {
        throw mapFailure(what, failure)
    } catch (failure: LinkageError) {
        throw mapFailure(what, failure)
    } catch (failure: RuntimeException) {
        throw mapFailure(what, failure)
    }

    private fun mapFailure(what: String, failure: Throwable): RpcException {
        if (failure is RpcException) {
            return failure
        }
        val code = when (failure) {
            is SecurityException -> ErrorCode.PERMISSION_DENIED
            is RemoteException -> ErrorCode.UNAVAILABLE
            is IllegalArgumentException -> ErrorCode.NOT_FOUND
            else -> ErrorCode.INTERNAL
        }
        return RpcException(code, "could not $what: ${failure.describe()}", failure)
    }

    private companion object {
        const val CALLING_PACKAGE = "android"
        const val UNINSTALL_TIMEOUT_SECONDS = 60L
        const val DELETE_SUCCEEDED = 1
        const val PENDING = Int.MIN_VALUE
        const val AWAITING_USER = Int.MIN_VALUE + 1
    }
}
