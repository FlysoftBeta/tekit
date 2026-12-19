package app.tekit

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PatternMatcher
import android.provider.Settings
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.vpn.CrossProfileVpnAuthorizationActivity
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.VpnController

internal enum class ProfileVpnReadiness(val label: Int) {
    READY(R.string.vpn_policy_ready),
    OTHER_PACKAGE(R.string.vpn_policy_other_package),
    NEEDS_ADMIN(R.string.vpn_policy_needs_admin),
    NEEDS_CONFIGURATION(R.string.vpn_policy_needs_configuration),
    NEEDS_AUTHORIZATION(R.string.vpn_policy_needs_authorization),
    NEEDS_ADMIN_TO_DISABLE(R.string.vpn_policy_needs_admin_to_disable),
    NEEDS_CLEAR(R.string.vpn_policy_needs_clear),
    INACTIVE(R.string.vpn_policy_inactive),
    UNAVAILABLE(R.string.vpn_policy_unavailable),
}

/** Reads and manages the VPN policy for the Android user of this process. */
internal class ProfileVpnPolicy(private val context: Context) {
    private val packageName = context.packageName
    private val admin = ComponentName(context, PrimaryAdminReceiver::class.java)
    private val manager get() = context.getSystemService(DevicePolicyManager::class.java)
    private val secure get() = context.contentResolver

    fun readiness(wanted: Boolean? = null): ProfileVpnReadiness = runCatching {
        val owner = manager?.takeIf(::ownsPolicy)
        val locked = isLockdownEnabled(owner)
        val selected = try {
            selectedPackage(owner)
        } catch (_: SecurityException) {
            return if (owner == null) {
                ProfileVpnReadiness.NEEDS_ADMIN
            } else {
                ProfileVpnReadiness.UNAVAILABLE
            }
        }
        vpnReadiness(
            ownPackage = packageName,
            selectedPackage = selected,
            lockdown = locked,
            authorized = owner != null && selected == packageName && locked &&
                VpnController.consentIntent(context) == null,
            owner = owner != null,
            wanted = wanted,
        )
    }.getOrDefault(ProfileVpnReadiness.UNAVAILABLE)

    fun enable(): ProfileVpnReadiness {
        val current = readiness()
        if (current != ProfileVpnReadiness.NEEDS_CONFIGURATION &&
            current != ProfileVpnReadiness.NEEDS_AUTHORIZATION
        ) return current
        val owner = manager?.takeIf(::ownsPolicy) ?: return current
        val managedPackage = owner.getAlwaysOnVpnPackage(admin)
        if (!canChangeVpnPackage(packageName, managedPackage)) return ProfileVpnReadiness.OTHER_PACKAGE
        owner.setAlwaysOnVpnPackage(admin, packageName, true)
        check(owner.getAlwaysOnVpnPackage(admin) == packageName && isLockdownEnabled(owner)) {
            context.getString(R.string.vpn_policy_unverified)
        }
        return readiness()
    }

    fun disable() {
        val owner = manager?.takeIf(::ownsPolicy)
        if (selectedPackage(owner) != packageName) return
        checkNotNull(owner) {
            context.getString(R.string.vpn_policy_needs_admin)
        }
        check(canChangeVpnPackage(packageName, owner.getAlwaysOnVpnPackage(admin))) {
            context.getString(R.string.vpn_policy_other_package)
        }
        owner.setAlwaysOnVpnPackage(admin, null, false)
        val selectedAfter = selectedPackage(owner)
        check(selectedAfter != packageName && (!selectedAfter.isNullOrEmpty() || !isLockdownEnabled(owner))) {
            context.getString(R.string.vpn_policy_unverified)
        }
    }

    /** The Profile Owner forwards just the read-grant action from the work profile to its parent. */
    fun pairingIntent(): Intent {
        val profileOwner = checkNotNull(manager?.takeIf {
            it.isProfileOwnerApp(packageName) && it.isAdminActive(admin)
        }) { context.getString(R.string.vpn_pair_needs_owner) }
        val filter = IntentFilter(CrossProfileVpnSession.AUTHORIZATION_ACTION).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("content")
            addDataAuthority("$packageName.vpn-session", null)
            addDataPath("/connect/", PatternMatcher.PATTERN_PREFIX)
        }
        profileOwner.addCrossProfileIntentFilter(admin, filter, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        val authorization = CrossProfileVpnSession.authorizationIntent(context, CrossProfileVpnAuthorizationActivity::class.java)
        return checkNotNull(authorization) {
            context.getString(R.string.vpn_pair_unavailable)
        }
    }

    private fun ownsPolicy(manager: DevicePolicyManager): Boolean =
        (manager.isProfileOwnerApp(packageName) || manager.isDeviceOwnerApp(packageName)) &&
            manager.isAdminActive(admin)

    private fun selectedPackage(owner: DevicePolicyManager?): String? =
        if (owner != null) owner.getAlwaysOnVpnPackage(admin)
        else Settings.Secure.getString(secure, ALWAYS_ON_PACKAGE)

    private fun isLockdownEnabled(owner: DevicePolicyManager?): Boolean =
        if (owner != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            owner.isAlwaysOnVpnLockdownEnabled(admin)
        } else {
            Settings.Secure.getInt(secure, LOCKDOWN, 0) == 1
        }

    private companion object {
        const val ALWAYS_ON_PACKAGE = "always_on_vpn_app"
        const val LOCKDOWN = "always_on_vpn_lockdown"
    }
}

internal fun canChangeVpnPackage(ownPackage: String, selectedPackage: String?): Boolean =
    selectedPackage.isNullOrEmpty() || selectedPackage == ownPackage

internal fun vpnReadiness(
    ownPackage: String,
    selectedPackage: String?,
    lockdown: Boolean,
    authorized: Boolean,
    owner: Boolean,
    wanted: Boolean? = null,
): ProfileVpnReadiness = when {
    !canChangeVpnPackage(ownPackage, selectedPackage) -> ProfileVpnReadiness.OTHER_PACKAGE
    wanted == false && selectedPackage.isNullOrEmpty() && !lockdown -> ProfileVpnReadiness.INACTIVE
    wanted == false && selectedPackage.isNullOrEmpty() -> ProfileVpnReadiness.UNAVAILABLE
    wanted == false && !owner -> ProfileVpnReadiness.NEEDS_ADMIN_TO_DISABLE
    wanted == false -> ProfileVpnReadiness.NEEDS_CLEAR
    !owner -> ProfileVpnReadiness.NEEDS_ADMIN
    selectedPackage == ownPackage && lockdown && authorized -> ProfileVpnReadiness.READY
    selectedPackage != ownPackage || !lockdown -> ProfileVpnReadiness.NEEDS_CONFIGURATION
    else -> ProfileVpnReadiness.NEEDS_AUTHORIZATION
}
