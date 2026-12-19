package app.tekit

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import app.tekit.primary.PrimaryAdminReceiver

internal enum class ManagementUiAccess {
    ALLOWED,
    REINSTALL_PRIMARY,
    REINSTALL_COMPANION,
    CLOSE,
}

internal enum class ProductUiEntry {
    PRIMARY,
    DOCK,
    COMPANION_VPN;

    fun access(
        role: RuntimeRole,
        primaryAllowed: () -> Boolean,
        companionVpnAllowed: () -> Boolean,
    ): ManagementUiAccess = when (role) {
        RuntimeRole.PRIMARY -> when {
            !primaryAllowed() -> ManagementUiAccess.REINSTALL_PRIMARY
            this == COMPANION_VPN -> ManagementUiAccess.CLOSE
            else -> ManagementUiAccess.ALLOWED
        }
        RuntimeRole.COMPANION -> when (this) {
            PRIMARY -> ManagementUiAccess.CLOSE
            DOCK -> ManagementUiAccess.ALLOWED
            COMPANION_VPN -> if (companionVpnAllowed()) {
                ManagementUiAccess.ALLOWED
            } else {
                ManagementUiAccess.REINSTALL_COMPANION
            }
        }
        RuntimeRole.UNSUPPORTED -> ManagementUiAccess.REINSTALL_PRIMARY
    }
}

internal class ManagementUiAuthority(private val context: Context) {
    private val admin = ComponentName(context, PrimaryAdminReceiver::class.java)

    fun primaryAllowed(): Boolean = verifyManagementAuthority {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        manager.isProfileOwnerApp(context.packageName) &&
            manager.isAdminActive(admin) &&
            manager.isManagedProfile(admin) &&
            canReadOwnVpnPolicy(manager)
    }

    fun companionVpnAllowed(): Boolean = verifyManagementAuthority {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        (manager.isDeviceOwnerApp(context.packageName) || manager.isProfileOwnerApp(context.packageName)) &&
            manager.isAdminActive(admin) &&
            canReadOwnVpnPolicy(manager)
    }

    private fun canReadOwnVpnPolicy(manager: DevicePolicyManager): Boolean {
        // The owner-only getters check authority for this exact receiver. An unset VPN is valid.
        manager.getAlwaysOnVpnPackage(admin)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) manager.isAlwaysOnVpnLockdownEnabled(admin)
        return true
    }
}

internal inline fun verifyManagementAuthority(verify: () -> Boolean): Boolean =
    try {
        verify()
    } catch (_: RuntimeException) {
        // A successful Android policy query is required before showing product UI.
        false
    }
