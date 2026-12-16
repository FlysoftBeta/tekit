package app.tekit.adb

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import app.tekit.protocol.Endpoints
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
 * The write sets the AppOp for the package's UID in the requested user. The App's own
 * `VpnService.prepare` consent is separate from the AppOp: this object grants the AppOp and the
 * App obtains its consent.
 */
internal object ShellAppOps {
    /**
     * Sets `android:activate_vpn` to `MODE_ALLOWED` for [packageName] in [userId], which
     * defaults to the main user.
     *
     * The package manager lookup reports the main user's UID; [appUidForUser] maps its app id
     * into [userId]. The App's `VpnService.prepare` consent is not part of this write.
     */
    fun allowVpn(
        shellContext: Context,
        packageName: String,
        userId: Int = Endpoints.USER_ID,
    ) {
        requireValidUserId(userId)
        val manager = shellContext.getSystemService(AppOpsManager::class.java)
            ?: throw BootstrapFailure("the app ops manager is unavailable")
        val uid = try {
            val mainUid = shellContext.packageManager.getApplicationInfo(packageName, 0).uid
            appUidForUser(mainUid, userId)
        } catch (failure: PackageManager.NameNotFoundException) {
            throw BootstrapFailure(
                "$packageName is not installed, so its app op cannot be set: ${failure.describe()}",
                failure,
            )
        }
        setMode(manager, OP_ACTIVATE_VPN, uid, packageName, AppOpsManager.MODE_ALLOWED)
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

/**
 * Maps [mainUid], the package's UID in the bootstrap's main user, to its UID in [userId].
 *
 * Android app UIDs are `userId * 100000 + appId`; the main user contributes no prefix, so the
 * app id is the remainder of the per-user range.
 */
internal fun appUidForUser(mainUid: Int, userId: Int): Int {
    requireValidUserId(userId)
    val uid = userId.toLong() * PER_USER_RANGE + (mainUid % PER_USER_RANGE).toLong()
    require(uid <= Int.MAX_VALUE.toLong()) {
        "user $userId produces an app UID outside the Android uid range"
    }
    return uid.toInt()
}

private const val PER_USER_RANGE = 100_000
