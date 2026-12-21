package app.tekit.companion

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import android.provider.Settings
import app.tekit.vpn.ALWAYS_ON_VPN_LOCKDOWN
import app.tekit.vpn.ALWAYS_ON_VPN_PACKAGE
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnController

/** Reads the Main User VPN policy configured through Android Settings. */
internal class CompanionVpnPolicy(private val context: Context) {
    fun isReady(): Boolean = readiness(wanted = true) == ProfileVpnReadiness.READY

    fun readiness(wanted: Boolean?): ProfileVpnReadiness = try {
        val resolver = context.contentResolver
        companionVpnReadiness(
            ownPackage = context.packageName,
            selectedPackage = Settings.Secure.getString(resolver, ALWAYS_ON_VPN_PACKAGE),
            lockdown = Settings.Secure.getInt(resolver, ALWAYS_ON_VPN_LOCKDOWN, 0) == 1,
            wanted = wanted,
        ) { configured ->
            if (configured) VpnController.consentIntent(context) == null else hasVpnConsent()
        }
    } catch (_: RuntimeException) {
        ProfileVpnReadiness.UNAVAILABLE
    }

    @Suppress("DEPRECATION")
    private fun hasVpnConsent(): Boolean {
        // On Android 9 VPN Settings lists consented apps. Check consent without preparing a
        // connection here, since prepare() could take over an active VPN before policy is set.
        val appOps = checkNotNull(context.getSystemService(AppOpsManager::class.java))
        return appOps.checkOpNoThrow("android:activate_vpn", Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }
}

internal fun companionVpnReadiness(
    ownPackage: String,
    selectedPackage: String?,
    lockdown: Boolean,
    wanted: Boolean?,
    authorized: (configured: Boolean) -> Boolean,
): ProfileVpnReadiness {
    if (!selectedPackage.isNullOrEmpty() && selectedPackage != ownPackage) return ProfileVpnReadiness.OTHER_PACKAGE
    if (wanted == false) {
        return when {
            selectedPackage == ownPackage -> ProfileVpnReadiness.NEEDS_CLEAR
            lockdown -> ProfileVpnReadiness.UNAVAILABLE
            else -> ProfileVpnReadiness.INACTIVE
        }
    }
    val configured = selectedPackage == ownPackage && lockdown
    return when {
        !authorized(configured) -> ProfileVpnReadiness.NEEDS_AUTHORIZATION
        configured -> ProfileVpnReadiness.READY
        else -> ProfileVpnReadiness.NEEDS_CONFIGURATION
    }
}
