package app.tekit.adb

import android.content.pm.IPackageManager
import android.content.pm.PackageManager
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
 * The App runs as its own uid and writes `/sdcard/tekit/daemon.sh`, so both storage permissions
 * are granted to it right after the install. The grant goes through the package service: the shell
 * uid (2000) holds `GRANT_RUNTIME_PERMISSIONS`, and `grantRuntimePermission` is what a `pm grant`
 * would call, without a `pm` process.
 *
 * `grantRuntimePermission` is not part of the compile-time [IPackageManager] subset, so the
 * interface method is looked up on the runtime class. The package service treats a repeated grant
 * as a no-op, so a bootstrap rerun is idempotent.
 */
internal object ShellPermissions {
    /** Grants both storage permissions to [Endpoints.APP_PACKAGE]. */
    fun grantStorage() {
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        val grant = grantRuntimePermission()
        for (permission in STORAGE_PERMISSIONS) {
            invoke(grant, packageManager, permission)
            Log.i(TAG, "granted $permission to ${Endpoints.APP_PACKAGE}")
        }
    }

    /**
     * Fails when either storage permission is missing from [Endpoints.APP_PACKAGE], without
     * granting or revoking anything. Hydrate runs against an installed App whose permissions the
     * user may have changed, so a missing permission is reported instead of being restored.
     */
    fun requireStorageGranted(packageManager: PackageManager) {
        for (permission in STORAGE_PERMISSIONS) {
            val granted = try {
                packageManager.checkPermission(permission, Endpoints.APP_PACKAGE) ==
                    PackageManager.PERMISSION_GRANTED
            } catch (failure: SecurityException) {
                throw BootstrapFailure(
                    "not allowed to check $permission for ${Endpoints.APP_PACKAGE}: " +
                        failure.describe(),
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw BootstrapFailure(
                    "could not check $permission for ${Endpoints.APP_PACKAGE}: " +
                        failure.describe(),
                    failure,
                )
            }
            if (!granted) {
                throw BootstrapFailure(
                    "$permission is not granted to ${Endpoints.APP_PACKAGE}; hydrate never " +
                        "grants permissions. Restore the permission through the App, then rerun",
                )
            }
        }
        Log.i(TAG, "the storage permissions are granted to ${Endpoints.APP_PACKAGE}")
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

    private fun invoke(grant: Method, packageManager: IPackageManager, permission: String) {
        try {
            grant.invoke(packageManager, Endpoints.APP_PACKAGE, permission, Endpoints.USER_ID)
        } catch (failure: InvocationTargetException) {
            throw mapFailure(permission, failure.targetException ?: failure)
        } catch (failure: SecurityException) {
            throw mapFailure(permission, failure)
        } catch (failure: RemoteException) {
            throw mapFailure(permission, failure)
        } catch (failure: IllegalArgumentException) {
            throw mapFailure(permission, failure)
        }
    }

    /** Keeps the permission name in every message: the two grants fail independently. */
    private fun mapFailure(permission: String, failure: Throwable): BootstrapFailure {
        if (failure is BootstrapFailure) {
            return failure
        }
        val detail = when (failure) {
            is SecurityException ->
                "the package service refused $permission for ${Endpoints.APP_PACKAGE}: "
            is RemoteException ->
                "the package service failed while granting $permission to " +
                    "${Endpoints.APP_PACKAGE}: "
            is IllegalArgumentException ->
                "the package service rejected $permission for ${Endpoints.APP_PACKAGE}: "
            else -> "could not grant $permission to ${Endpoints.APP_PACKAGE}: "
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
