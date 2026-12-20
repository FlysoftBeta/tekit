package app.tekit.ui

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import app.tekit.RoleResolver
import app.tekit.RuntimeRole
import app.tekit.currentUserId
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints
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

    fun primaryAllowed(): Boolean = verifyManagementAuthority {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        manager.isProfileOwnerApp(context.packageName) &&
            manager.isAdminActive(admin) &&
            manager.isManagedProfile(admin) &&
            canReadOwnVpnPolicy(manager)
    }

    fun mainUserVpnAllowed(): Boolean = verifyManagementAuthority {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        (manager.isDeviceOwnerApp(context.packageName) || manager.isProfileOwnerApp(context.packageName)) &&
            manager.isAdminActive(admin) &&
            canReadOwnVpnPolicy(manager)
    }

    fun primarySharingAllowed(): Boolean = verifyManagementAuthority {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        manager.isProfileOwnerApp(context.packageName) && manager.isAdminActive(admin) && manager.isManagedProfile(admin)
    }

    fun mainUserSharingAllowed(): Boolean = verifyManagementAuthority {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        (manager.isDeviceOwnerApp(context.packageName) || manager.isProfileOwnerApp(context.packageName)) &&
            manager.isAdminActive(admin)
    }

    fun sharingRole(): RuntimeRole = RoleResolver.resolve(currentUserId(), {
        val profiles = context.getSystemService(UserManager::class.java)?.userProfiles.orEmpty()
        val main = UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE)
        Process.myUserHandle() in profiles && main in profiles
    }, ::primarySharingAllowed)

    private fun canReadOwnVpnPolicy(manager: DevicePolicyManager): Boolean {
        // The owner-only getters check authority for this exact receiver. An unset VPN is valid.
        manager.getAlwaysOnVpnPackage(admin)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) manager.isAlwaysOnVpnLockdownEnabled(admin)
        return true
    }
}
