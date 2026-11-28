package app.tekit.daemon.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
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
 * `ACTIVATE_VPN`, the always-on VPN package and lockdown. The daemon re-applies them on start,
 * every minute, right after Android reports that the App was force-stopped (which silently removes
 * its accessibility service) and once the user unlocks. Nothing is written before the unlock
 * because the secure settings of the direct-boot protected user do not exist yet.
 */
internal class PermissionGuard(
    private val scope: CoroutineScope,
    private val system: SystemContext,
) {
    private val mutex = Mutex()
    private val accessibilityComponent = "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.EngineerModeActivationService"

    fun start() {
        registerReceivers()
        scope.launch(Dispatchers.IO) {
            repairQuietly("startup")
            while (true) {
                delay(PERIOD_MS)
                repairQuietly("periodic")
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

    private suspend fun repairQuietly(reason: String) {
        try {
            repair()
        } catch (failure: RpcException) {
            Log.w(TAG, "permission repair ($reason) failed: ${failure.message}")
        }
    }

    private fun registerReceivers() {
        val restarted = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.data?.schemeSpecificPart != Endpoints.APP_PACKAGE) return
                // Wait for AccessibilityManagerService to persist its removal before overriding it.
                Handler(Looper.getMainLooper()).postDelayed({
                    scope.launch(Dispatchers.IO) { repairQuietly("after restart") }
                }, RESTART_REPAIR_DELAY_MS)
            }
        }
        val filter = IntentFilter(Intent.ACTION_PACKAGE_RESTARTED).apply { addDataScheme("package") }
        system.registerReceiver(filter, restarted)
        val unlocked = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                scope.launch(Dispatchers.IO) { repairQuietly("after unlock") }
            }
        }
        system.registerReceiver(IntentFilter(Intent.ACTION_USER_UNLOCKED), unlocked)
    }

    private companion object {
        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            activateVpn = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
        const val TAG = "teksystemd-permissions"
        const val PERIOD_MS = 60_000L
        const val RESTART_REPAIR_DELAY_MS = 300L
    }
}
