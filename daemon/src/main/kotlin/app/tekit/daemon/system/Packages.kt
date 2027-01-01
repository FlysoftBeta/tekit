package app.tekit.daemon.system

import android.content.ComponentName
import android.content.Intent
import android.content.pm.IPackageDeleteObserver2
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.VersionedPackage
import android.os.Build
import android.os.RemoteException
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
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
    fun packagesForUid(uid: Int): Set<String> = binderCall("look up the packages of uid $uid") {
        manager.getPackagesForUid(uid).orEmpty().toSet()
    }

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

    fun launcherIntentOnPie(packageName: String): Intent {
        requirePackageName(packageName)
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        val activity = binderCall("find the launcher activity for $packageName") {
            manager.queryIntentActivities(intent, null, 0, Endpoints.USER_ID)?.list.orEmpty()
                .filterIsInstance<ResolveInfo>()
                .mapNotNull { it.activityInfo }
                .firstOrNull { it.exported && it.enabled && it.packageName == packageName && it.permission.isNullOrEmpty() }
        } ?: throw RpcException(ErrorCode.NOT_FOUND, "$packageName has no available launcher activity")
        return intent.setComponent(ComponentName(packageName, activity.name))
    }

    /**
     * Deletes the highest installed version; user confirmation is reported as PERMISSION_DENIED.
     *
     * An already-absent package is success: PackageManager reports a generic failure for it, so the
     * package is checked before the delete and its return code is re-checked against the installed
     * state afterwards.
     */
    fun uninstall(packageName: String) {
        requirePackageName(packageName)
        if (!isInstalled(packageName)) {
            return
        }
        val result = AtomicInteger(UninstallResult.PENDING)
        val latch = CountDownLatch(1)
        val observer = object : IPackageDeleteObserver2.Stub() {
            override fun onUserActionRequired(intent: Intent) {
                result.compareAndSet(UninstallResult.PENDING, UninstallResult.AWAITING_USER)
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
            latch.await(Methods.PACKAGE_UNINSTALL_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            throw RpcException(ErrorCode.TIMEOUT, "uninstalling $packageName timed out")
        }
        val returnCode = result.get()
        when (UninstallResult.outcome(returnCode) { isInstalled(packageName) }) {
            UninstallOutcome.DONE -> Unit
            UninstallOutcome.NEEDS_USER -> throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the system requires user confirmation to uninstall $packageName",
            )
            UninstallOutcome.FAILED -> throw RpcException(
                ErrorCode.INTERNAL,
                "PackageManager refused to uninstall $packageName ($returnCode)",
            )
        }
    }

    /**
     * The binder method takes `callingPackage` on every supported version: at package level the
     * device only has the five parameter form. The four parameter form is the component signature
     * up to Android 13, so it must not be used here.
     */
    fun setApplicationEnabledSettingIfNeeded(packageName: String, newState: Int) {
        requirePackageName(packageName)
        val current = binderCall("read the enabled state of $packageName") {
            manager.getApplicationEnabledSetting(packageName, Endpoints.USER_ID)
        }
        if (current == newState) return
        binderCall("set $packageName enabled state to $newState") {
            manager.setApplicationEnabledSetting(
                packageName,
                newState,
                0,
                Endpoints.USER_ID,
                CALLING_PACKAGE,
            )
        }
    }

    fun setComponentEnabledSettingIfNeeded(component: ComponentName, newState: Int) {
        val current = binderCall("read the enabled state of $component") {
            manager.getComponentEnabledSetting(component, Endpoints.USER_ID)
        }
        if (current == newState) return
        binderCall("set $component enabled state to $newState") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager.setComponentEnabledSetting(
                    component,
                    newState,
                    0,
                    Endpoints.USER_ID,
                    CALLING_PACKAGE,
                )
            } else {
                manager.setComponentEnabledSetting(component, newState, 0, Endpoints.USER_ID)
            }
        }
    }

    /**
     * Reads the installed metadata of a package that may currently be hidden for the user.
     * `MATCH_UNINSTALLED_PACKAGES` makes the package service report hidden packages instead of
     * treating them as absent; null means the package is really not installed.
     */
    fun installedPackageInfo(packageName: String): PackageInfo? {
        requirePackageName(packageName)
        return try {
            getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
        }
    }

    /** Whether the package is currently hidden for the daemon user. */
    fun isApplicationHidden(packageName: String): Boolean {
        requirePackageName(packageName)
        return binderCall("read the hidden state of $packageName") {
            manager.getApplicationHiddenSettingAsUser(packageName, Endpoints.USER_ID)
        }
    }

    /** Changes visibility only when the package is in the opposite state. */
    fun setApplicationHiddenIfNeeded(packageName: String, hidden: Boolean) {
        if (isApplicationHidden(packageName) != hidden) {
            setApplicationHidden(packageName, hidden)
        }
    }

    /**
     * Hides or unhides [packageName] for the daemon user. PackageManager returns false when it
     * refuses the change, which is an error rather than a successful no-op.
     */
    private fun setApplicationHidden(packageName: String, hidden: Boolean) {
        requirePackageName(packageName)
        val changed = binderCall("set $packageName hidden to $hidden") {
            manager.setApplicationHiddenSettingAsUser(packageName, hidden, Endpoints.USER_ID)
        }
        if (!changed) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "PackageManager refused to set $packageName hidden=$hidden",
            )
        }
    }

    private fun isInstalled(packageName: String): Boolean = try {
        getPackageInfo(packageName)
        true
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) {
            false
        } else {
            throw failure
        }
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
    }
}

internal fun PackageInfo.installedVersionName(): String =
    versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

/** What one delete result means once the package's presence has been checked again. */
internal enum class UninstallOutcome {
    DONE,
    NEEDS_USER,
    FAILED,
}

/**
 * The PackageManager delete return codes and the decision they lead to. The observer's codes are
 * stable integer constants of `PackageManager`; the local [PENDING] and [AWAITING_USER] values only
 * distinguish "no reply yet" from "the system is asking the user" before the observer answers.
 */
internal object UninstallResult {
    const val DELETE_SUCCEEDED = 1
    const val DELETE_FAILED_INTERNAL_ERROR = -1
    const val PENDING = Int.MIN_VALUE
    const val AWAITING_USER = Int.MIN_VALUE + 1

    /**
     * Maps a delete return code to its outcome. A generic internal failure is success when the
     * package is absent by then: the package was removed before or while the delete ran, and the
     * caller asked for exactly that. [isInstalled] is only consulted for that code.
     */
    fun outcome(returnCode: Int, isInstalled: () -> Boolean): UninstallOutcome = when (returnCode) {
        DELETE_SUCCEEDED -> UninstallOutcome.DONE
        AWAITING_USER -> UninstallOutcome.NEEDS_USER
        DELETE_FAILED_INTERNAL_ERROR -> if (isInstalled()) {
            UninstallOutcome.FAILED
        } else {
            UninstallOutcome.DONE
        }
        else -> UninstallOutcome.FAILED
    }
}
