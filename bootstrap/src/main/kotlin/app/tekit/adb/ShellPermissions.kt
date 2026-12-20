package app.tekit.adb

import android.Manifest
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Applies and verifies the shell grants before starting the installed work profile Primary. */
internal object ShellPermissions {
    fun applyToPrimary(shellContext: Context, installed: InstalledPrimary) {
        val userId = installed.userId
        val packageManager = primaryPackageManager(userId)
        val grant = grantRuntimePermission()
        for (permission in PERMISSION_GRANTS) {
            invoke(grant, packageManager, permission, userId)
        }
        ShellAppOps.applyToPrimary(shellContext, verifyGrants(packageManager, userId), userId)
    }

    fun verifyPrimary(shellContext: Context, installed: InstalledPrimary) {
        val userId = installed.userId
        ShellAppOps.verifyPrimary(shellContext, verifyGrants(primaryPackageManager(userId), userId), userId)
    }

    private fun primaryPackageManager(userId: Int): IPackageManager {
        if (userId !in 1..Endpoints.MAX_USER_ID) {
            throw BootstrapFailure("Primary permissions require a work profile user, got $userId")
        }
        return IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
    }

    private fun verifyGrants(packageManager: IPackageManager, userId: Int): Int {
        val packageInfo = primaryPackageInfo(packageManager, userId)
        for (permission in PERMISSION_GRANTS) {
            val index = packageInfo.requestedPermissions?.indexOf(permission) ?: -1
            val flags = packageInfo.requestedPermissionsFlags?.getOrNull(index) ?: 0
            if (flags and PackageInfo.REQUESTED_PERMISSION_GRANTED == 0) {
                throw BootstrapFailure("${Endpoints.APP_PACKAGE} was not granted $permission for user $userId")
            }
            Log.i(TAG, "verified $permission for ${Endpoints.APP_PACKAGE} in user $userId")
        }
        val application = packageInfo.applicationInfo
            ?: throw BootstrapFailure("${Endpoints.APP_PACKAGE} has no application info for user $userId")
        return application.uid
    }

    private fun primaryPackageInfo(packageManager: IPackageManager, userId: Int): PackageInfo {
        val info = try {
            val flags = PackageManager.GET_PERMISSIONS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, flags.toLong(), userId)
            } else {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, flags, userId)
            }
        } catch (failure: Exception) {
            throw BootstrapFailure(
                "could not read Primary permission grants for user $userId: ${failure.describe()}",
                failure,
            )
        }
        return info ?: throw BootstrapFailure("${Endpoints.APP_PACKAGE} is not installed for user $userId")
    }

    /** The package service grant entry is outside the compile-time IPackageManager subset. */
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
        } catch (failure: ReflectiveOperationException) {
            throw mapFailure(permission, userId, failure)
        } catch (failure: IllegalArgumentException) {
            throw mapFailure(permission, userId, failure)
        }
    }

    /** Keeps the permission name in errors reported by the package service. */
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

    private val PERMISSION_GRANTS = listOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        // Android 9 stores the development grant as package-wide install permission state.
        Manifest.permission.WRITE_SECURE_SETTINGS,
    )
}
