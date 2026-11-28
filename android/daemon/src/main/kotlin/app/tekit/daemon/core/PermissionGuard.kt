package app.tekit.daemon.core

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the four permissions the App depends on: the accessibility service, AppOps
 * `ACTIVATE_VPN`, the always-on VPN package and lockdown.
 *
 * Android removes the App's accessibility service on force-stop, so the guard re-checks the four
 * settings every [POLL_MS] and writes the missing ones. Polling is used instead of a
 * `PACKAGE_RESTARTED` receiver because teksystemd's system Context is not an app registered with
 * ActivityManager and `registerReceiver` throws there.
 *
 * Nothing is written before the user unlocks because the secure settings of the direct-boot
 * protected user do not exist yet.
 */
internal class PermissionGuard(
    private val scope: CoroutineScope,
    private val system: SystemContext,
) {
    private val mutex = Mutex()
    private val accessibilityComponent = "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.EngineerModeActivationService"

    fun start() {
        scope.launch(Dispatchers.IO) {
            while (true) {
                repairQuietly()
                delay(POLL_MS)
            }
        }
    }

    suspend fun snapshot(): PermissionSnapshot {
        val appUid = appUid() ?: return NOTHING_SET
        return PermissionSnapshot(
            accessibility = accessibilityEnabled(),
            activateVpn = activateVpnAllowed(appUid),
            alwaysOnVpn = alwaysOnPackage() == Endpoints.APP_PACKAGE,
            lockdown = alwaysOnLockdown(),
        )
    }

    suspend fun repair(): PermissionSnapshot = mutex.withLock {
        if (!UserUnlock.isUnlocked(system)) return snapshot()
        val appUid = appUid() ?: return NOTHING_SET
        if (!accessibilityEnabled()) {
            system.putSecureString("enabled_accessibility_services", mergeAccessibility())
            system.putSecureString("accessibility_enabled", "1")
        }
        if (!activateVpnAllowed(appUid)) {
            system.allowAppOps(Endpoints.APP_PACKAGE, appUid, Endpoints.APP_OP_ACTIVATE_VPN)
        }
        if (alwaysOnPackage() != Endpoints.APP_PACKAGE) {
            system.putSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP, Endpoints.APP_PACKAGE)
        }
        if (!alwaysOnLockdown()) {
            system.putSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN, "1")
        }
        snapshot()
    }

    private fun appUid(): Int? = try {
        Framework.packageUid(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        null
    }

    private fun accessibilityEnabled(): Boolean {
        val enabled = system.secureString("enabled_accessibility_services") ?: return false
        return enabled.split(':').any { it.trim() == accessibilityComponent }
    }

    private fun activateVpnAllowed(appUid: Int): Boolean = try {
        system.appOpsMode(Endpoints.APP_PACKAGE, appUid, Endpoints.APP_OP_ACTIVATE_VPN) ==
            android.app.AppOpsManager.MODE_ALLOWED
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read the ACTIVATE_VPN app op: ${failure.message}")
        false
    }

    private fun alwaysOnPackage(): String? = system.secureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP)

    private fun alwaysOnLockdown(): Boolean {
        val value = system.secureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN) ?: return false
        return value != "0" && value != "false"
    }

    private fun mergeAccessibility(): String {
        val current = system.secureString("enabled_accessibility_services").orEmpty()
        val entries = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (entries.none { it == accessibilityComponent }) entries += accessibilityComponent
        return entries.joinToString(":")
    }

    private suspend fun repairQuietly() {
        try {
            repair()
        } catch (failure: RpcException) {
            Log.w(TAG, "permission repair failed: ${failure.message}")
        }
    }

    private companion object {
        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            activateVpn = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
        const val TAG = "teksystemd-permissions"
        const val POLL_MS = 10_000L
    }
}
