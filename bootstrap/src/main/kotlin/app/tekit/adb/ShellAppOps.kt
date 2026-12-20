package app.tekit.adb

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * AppOps writes for the shell bootstrap.
 *
 * The shell package Context supplies the AppOps manager. Its hidden `setMode` is resolved as
 * the string-operation method on releases that have it and the int-operation method otherwise.
 *
 * The AppOps use the installed Primary's UID. Primary handles `VpnService.prepare` and Android
 * handles installer confirmation when the corresponding features are used.
 */
internal object ShellAppOps {
    fun applyToPrimary(shellContext: Context, uid: Int, userId: Int) =
        checkPrimaryModes(shellContext, uid, userId, setAllowed = true)

    fun verifyPrimary(shellContext: Context, uid: Int, userId: Int) =
        checkPrimaryModes(shellContext, uid, userId, setAllowed = false)

    private fun checkPrimaryModes(shellContext: Context, uid: Int, userId: Int, setAllowed: Boolean) {
        val manager = shellContext.getSystemService(AppOpsManager::class.java)
            ?: throw BootstrapFailure("the app ops manager is unavailable")
        checkMode(manager, AppOpsManager.OPSTR_WRITE_SETTINGS, uid, userId, setAllowed)
        checkMode(manager, OP_ACTIVATE_VPN, uid, userId, setAllowed)

        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            val users = shellContext.getSystemService(UserManager::class.java)
                ?: throw BootstrapFailure("the user service is unavailable")
            val restrictions = users.getUserRestrictions(UserHandle.getUserHandleForUid(uid))
            if (restrictions.getBoolean(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) ||
                restrictions.getBoolean(UserManager.DISALLOW_INSTALL_APPS)
            ) {
                if (setAllowed) {
                    val message = "Android policy blocks external app installation in work profile user $userId"
                    Log.i(TAG, message)
                    System.err.println("$TAG: $message")
                }
            } else {
                checkMode(manager, OP_REQUEST_INSTALL_PACKAGES, uid, userId, setAllowed)
            }
        }
    }

    private fun checkMode(manager: AppOpsManager, operation: String, uid: Int, userId: Int, setAllowed: Boolean) {
        val packageName = Endpoints.APP_PACKAGE
        if (setAllowed) setMode(manager, operation, uid, packageName, AppOpsManager.MODE_ALLOWED)
        val observed = try {
            manager.checkOpNoThrow(operation, uid, packageName)
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not verify $operation for $packageName in user $userId: ${failure.describe()}",
                failure,
            )
        }
        if (observed != AppOpsManager.MODE_ALLOWED) {
            throw BootstrapFailure(
                "Android did not allow $operation for $packageName in user $userId (AppOps mode $observed)",
            )
        }
        Log.i(TAG, "verified $operation for $packageName in user $userId")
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

    private const val TAG = "tekit-adb"
    private const val OP_ACTIVATE_VPN = "android:activate_vpn"
    private const val OP_REQUEST_INSTALL_PACKAGES = "android:request_install_packages"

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
