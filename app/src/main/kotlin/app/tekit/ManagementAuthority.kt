package app.tekit

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints

internal class ManagementAuthority(private val context: Context) {
    private val admin = ComponentName(context, PrimaryAdminReceiver::class.java)

    fun resolveRole(): RuntimeRole = RoleResolver.resolve(currentUserId(), ::primaryAllowed, ::companionAllowed)

    fun primaryAllowed(): Boolean = primaryAllowed(currentUserId(), ::readManagedProfileUser) {
        sharesMainUserProfileGroup() && withPolicyManager { manager ->
            hasManagedProfileAuthority(manager) && canReadOwnVpnPolicy(manager)
        }
    }

    fun companionAllowed(): Boolean = companionAllowed(currentUserId()) {
        withPolicyManager { manager ->
            hasMainUserAuthority(manager) && canReadOwnVpnPolicy(manager)
        }
    }

    private fun readManagedProfileUser(): Int? = ManagedProfilePointer.read(context)

    private fun sharesMainUserProfileGroup(): Boolean {
        val profiles = context.getSystemService(UserManager::class.java)?.userProfiles ?: return false
        val mainUser = UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE)
        return Process.myUserHandle() in profiles && mainUser in profiles
    }

    private inline fun withPolicyManager(verify: (DevicePolicyManager) -> Boolean): Boolean =
        context.getSystemService(DevicePolicyManager::class.java)?.let(verify) == true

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
            hasLocalAuthority: () -> Boolean,
        ): Boolean = verifyManagementAuthority {
            userId != Endpoints.USER_ID && readManagedProfileUser() == userId && hasLocalAuthority()
        }

        fun companionAllowed(userId: Int, hasLocalAuthority: () -> Boolean): Boolean = verifyManagementAuthority {
            userId == Endpoints.USER_ID && hasLocalAuthority()
        }
    }
}

internal inline fun verifyManagementAuthority(verify: () -> Boolean): Boolean =
    try {
        verify()
    } catch (_: RuntimeException) {
        // An unavailable Android query cannot grant access.
        false
    }
