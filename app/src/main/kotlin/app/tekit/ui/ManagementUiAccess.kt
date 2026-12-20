package app.tekit.ui

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import app.tekit.RoleResolver
import app.tekit.RuntimeRole
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.verifyManagementAuthority

internal enum class ManagementUiAccess {
    ALLOWED,
    REINSTALL_PRIMARY,
    REINSTALL_COMPANION,
    CLOSE,
}

internal enum class ProductUiEntry {
    PRIMARY,
    DOCK,
    COMPANION_VPN,
    STATUS_SHARING,
    STATUS_SHARING_CONSENT;

    val checksSharingAuthority: Boolean get() = this == STATUS_SHARING || this == STATUS_SHARING_CONSENT

    fun access(
        role: RuntimeRole,
        primaryAllowed: () -> Boolean,
        mainUserVpnAllowed: () -> Boolean,
    ): ManagementUiAccess = when (role) {
        RuntimeRole.PRIMARY -> when {
            !primaryAllowed() -> ManagementUiAccess.REINSTALL_PRIMARY
            this == COMPANION_VPN || this == STATUS_SHARING_CONSENT -> ManagementUiAccess.CLOSE
            else -> ManagementUiAccess.ALLOWED
        }
        RuntimeRole.COMPANION -> when {
            !mainUserVpnAllowed() -> ManagementUiAccess.REINSTALL_COMPANION
            this == PRIMARY -> ManagementUiAccess.CLOSE
            else -> ManagementUiAccess.ALLOWED
        }
        RuntimeRole.UNSUPPORTED -> ManagementUiAccess.REINSTALL_PRIMARY
    }
}

internal class ManagementUiAuthority(private val context: Context) {
    private val admin = ComponentName(context, PrimaryAdminReceiver::class.java)

    fun primaryAllowed(): Boolean = verifyPolicyAuthority { manager ->
        hasManagedProfileAuthority(manager) && canReadOwnVpnPolicy(manager)
    }

    fun mainUserVpnAllowed(): Boolean = verifyPolicyAuthority { manager ->
        hasMainUserAuthority(manager) && canReadOwnVpnPolicy(manager)
    }

    fun primarySharingAllowed(): Boolean = verifyPolicyAuthority(::hasManagedProfileAuthority)

    fun mainUserSharingAllowed(): Boolean = verifyPolicyAuthority(::hasMainUserAuthority)

    fun sharingRole(): RuntimeRole = RoleResolver.resolve(context, ::primarySharingAllowed)

    private inline fun verifyPolicyAuthority(verify: (DevicePolicyManager) -> Boolean): Boolean =
        verifyManagementAuthority {
            val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
            verify(manager)
        }

    private fun hasManagedProfileAuthority(manager: DevicePolicyManager): Boolean =
        manager.isProfileOwnerApp(context.packageName) &&
            manager.isAdminActive(admin) &&
            manager.isManagedProfile(admin)

    private fun hasMainUserAuthority(manager: DevicePolicyManager): Boolean =
        (manager.isDeviceOwnerApp(context.packageName) || manager.isProfileOwnerApp(context.packageName)) &&
            manager.isAdminActive(admin)

    private fun canReadOwnVpnPolicy(manager: DevicePolicyManager): Boolean {
        // The owner-only getters check authority for this exact receiver. An unset VPN is valid.
        manager.getAlwaysOnVpnPackage(admin)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) manager.isAlwaysOnVpnLockdownEnabled(admin)
        return true
    }
}
