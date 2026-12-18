package app.tekit.adb

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.IPackageManager
import android.os.Build
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * AppOps writes for the shell bootstrap.
 *
 * [AppOpsManager.setMode] is hidden, so both of its shapes are resolved reflectively: the
 * string-operation method on releases that have it, and the int-operation method on older ones.
 *
 * The manager comes from the `com.android.shell` package Context. [AppOpsManager.setMode] is
 * authorized by the shell uid's grants; a refusal is reported as a failure and never falls back
 * to the `appops` CLI.
 *
 * The write sets the AppOp for the package's UID in the requested user. The package UID is read
 * from the package service for that user, so the package does not need an installation in the
 * main user. The App's own `VpnService.prepare` consent is separate from the AppOp: this object
 * grants the AppOp and the App obtains its consent.
 */
internal object ShellAppOps {
    /**
     * Sets `android:activate_vpn` to `MODE_ALLOWED` for [packageName] in [userId]. The caller
     * passes the target user explicitly; the bootstrap passes the managed profile. The App's
     * `VpnService.prepare` consent is not part of this write.
     */
    fun allowVpn(
        shellContext: Context,
        packageName: String,
        userId: Int,
    ) {
        requireValidUserId(userId)
        val manager = shellContext.getSystemService(AppOpsManager::class.java)
            ?: throw BootstrapFailure("the app ops manager is unavailable")
        val uid = packageUid(packageName, userId)
        setMode(manager, OP_ACTIVATE_VPN, uid, packageName, AppOpsManager.MODE_ALLOWED)
    }

    private fun packageUid(packageName: String, userId: Int): Int {
        val packageManager = try {
            IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not get the package service: ${failure.describe()}",
                failure,
            )
        } ?: throw BootstrapFailure("the package service is unavailable")
        val uid = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageUid(packageName, 0L, userId)
            } else {
                packageManager.getPackageUid(packageName, 0, userId)
            }
        } catch (failure: RemoteException) {
            throw BootstrapFailure(
                "the package service failed while looking up $packageName in user $userId: " +
                    failure.describe(),
                failure,
            )
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "the shell uid is not allowed to look up $packageName in user $userId: " +
                    failure.describe(),
                failure,
            )
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not look up $packageName in user $userId: ${failure.describe()}",
                failure,
            )
        }
        if (uid <= 0) {
            throw BootstrapFailure(
                "$packageName is not installed for user $userId, so its app op cannot be set",
            )
        }
        return uid
    }

    private fun setMode(
        manager: AppOpsManager,
        operation: String,
        uid: Int,
        packageName: String,
        mode: Int,
    ) {
        try {
            val stringOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
                candidate.name == "setMode" &&
                    candidate.parameterTypes.contentEquals(STRING_SET_MODE)
            }
            if (stringOverload != null) {
                stringOverload.invoke(manager, operation, uid, packageName, mode)
                return
            }
            val op = AppOpsManager::class.java
                .getMethod("strOpToOp", String::class.java)
                .invoke(null, operation) as? Int
                ?: throw BootstrapFailure("AppOpsManager does not know $operation")
            val intOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
                candidate.name == "setMode" &&
                    candidate.parameterTypes.contentEquals(INT_SET_MODE)
            } ?: throw BootstrapFailure("AppOpsManager has no usable setMode")
            intOverload.invoke(manager, op, uid, packageName, mode)
        } catch (failure: InvocationTargetException) {
            throw mapFailure(operation, packageName, failure.targetException ?: failure)
        } catch (failure: SecurityException) {
            throw mapFailure(operation, packageName, failure)
        } catch (failure: ReflectiveOperationException) {
            throw mapFailure(operation, packageName, failure)
        } catch (failure: LinkageError) {
            throw mapFailure(operation, packageName, failure)
        } catch (failure: RuntimeException) {
            throw mapFailure(operation, packageName, failure)
        }
    }

    private fun mapFailure(
        operation: String,
        packageName: String,
        failure: Throwable,
    ): BootstrapFailure {
        if (failure is BootstrapFailure) {
            return failure
        }
        val detail = if (failure is SecurityException) {
            "the shell uid is not allowed to set $operation for $packageName: ${failure.describe()}"
        } else {
            "could not set $operation for $packageName: ${failure.describe()}"
        }
        return BootstrapFailure(detail, failure)
    }

    private const val OP_ACTIVATE_VPN = "android:activate_vpn"

    private val STRING_SET_MODE: Array<Class<*>> = arrayOf(
        String::class.java,
        Int::class.javaPrimitiveType!!,
        String::class.java,
        Int::class.javaPrimitiveType!!,
    )
    private val INT_SET_MODE: Array<Class<*>> = arrayOf(
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!,
        String::class.java,
        Int::class.javaPrimitiveType!!,
    )
}
