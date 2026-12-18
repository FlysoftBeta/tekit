package app.tekit.adb

import android.content.pm.IPackageManager
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Runtime permission grants for the shell bootstrap.
 *
 * The App runs as its own uid and owns `/sdcard/tekit/logbuffer` and picks install sources from
 * shared storage, so both storage permissions are granted to it in the managed profile where the
 * bootstrap installs it. The grant goes through
 * the package service: the shell uid (2000) holds `GRANT_RUNTIME_PERMISSIONS`, and
 * `grantRuntimePermission` is what a `pm grant` would call, without a `pm` process.
 *
 * `grantRuntimePermission` is not part of the compile-time [IPackageManager] subset, so the
 * interface method is looked up on the runtime class. The package service treats a repeated grant
 * as a no-op, so a bootstrap rerun is idempotent.
 */
internal object ShellPermissions {
    /**
     * Grants both storage permissions to [Endpoints.APP_PACKAGE] in [userId]. The caller passes
     * the target user explicitly; the bootstrap passes the managed profile.
     */
    fun grantStorage(userId: Int) {
        requireValidUserId(userId)
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        val grant = grantRuntimePermission()
        for (permission in STORAGE_PERMISSIONS) {
            invoke(grant, packageManager, permission, userId)
            Log.i(TAG, "granted $permission to ${Endpoints.APP_PACKAGE} for user $userId")
        }
    }

    private fun grantRuntimePermission(): Method = try {
        IPackageManager::class.java.getMethod(
            GRANT_RUNTIME_PERMISSION,
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure(
            "this release has no IPackageManager.$GRANT_RUNTIME_PERMISSION: ${failure.describe()}",
            failure,
        )
    }

    private fun invoke(
        grant: Method,
        packageManager: IPackageManager,
        permission: String,
        userId: Int,
    ) {
        try {
            grant.invoke(packageManager, Endpoints.APP_PACKAGE, permission, userId)
        } catch (failure: InvocationTargetException) {
            throw mapFailure(permission, userId, failure.targetException ?: failure)
        } catch (failure: SecurityException) {
            throw mapFailure(permission, userId, failure)
        } catch (failure: RemoteException) {
            throw mapFailure(permission, userId, failure)
        } catch (failure: IllegalArgumentException) {
            throw mapFailure(permission, userId, failure)
        }
    }

    /** Keeps the permission name in every message: the two grants fail independently. */
    private fun mapFailure(permission: String, userId: Int, failure: Throwable): BootstrapFailure {
        if (failure is BootstrapFailure) {
            return failure
        }
        val detail = when (failure) {
            is SecurityException ->
                "the package service refused $permission for ${Endpoints.APP_PACKAGE} " +
                    "in user $userId: "
            is RemoteException ->
                "the package service failed while granting $permission to " +
                    "${Endpoints.APP_PACKAGE} in user $userId: "
            is IllegalArgumentException ->
                "the package service rejected $permission for ${Endpoints.APP_PACKAGE} " +
                    "in user $userId: "
            else -> "could not grant $permission to ${Endpoints.APP_PACKAGE} in user $userId: "
        }
        return BootstrapFailure(detail + failure.describe(), failure)
    }

    private const val TAG = "tekit-adb"
    private const val GRANT_RUNTIME_PERMISSION = "grantRuntimePermission"

    private val STORAGE_PERMISSIONS = listOf(
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
    )
}
