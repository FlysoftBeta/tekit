package app.tekit

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints

internal class ManagementAuthority(private val context: Context) {
    private val admin = ComponentName(context, PrimaryAdminReceiver::class.java)

    fun primaryAllowed(): Boolean = primaryAllowed(currentUserId(), ::readManagedProfileUser) {
        verifyPolicyAuthority { manager ->
            hasManagedProfileAuthority(manager) && canReadOwnVpnPolicy(manager)
        }
    }

    fun companionAllowed(): Boolean = currentUserId() == Endpoints.USER_ID && verifyPolicyAuthority { manager ->
        hasMainUserAuthority(manager) && canReadOwnVpnPolicy(manager)
    }

    fun isCurrentProfileSelected(): Boolean = isSelectedProfile(currentUserId(), ::readManagedProfileUser)

    fun primarySharingAllowed(): Boolean = currentUserId() != Endpoints.USER_ID &&
        verifyPolicyAuthority { manager ->
            sharesMainUserProfileGroup(context) && hasManagedProfileAuthority(manager)
        }

    fun companionSharingAllowed(): Boolean = currentUserId() == Endpoints.USER_ID &&
        verifyPolicyAuthority(::hasMainUserAuthority)

    private fun readManagedProfileUser(): Int? = ManagedProfilePointer.read(context)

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

    companion object {
        fun primaryAllowed(
            userId: Int,
            readManagedProfileUser: () -> Int?,
            hasPolicyAuthority: () -> Boolean,
        ): Boolean = isSelectedProfile(userId, readManagedProfileUser) && hasPolicyAuthority()

        fun isSelectedProfile(userId: Int, readManagedProfileUser: () -> Int?): Boolean =
            userId != Endpoints.USER_ID && readManagedProfileUser() == userId
    }
}
