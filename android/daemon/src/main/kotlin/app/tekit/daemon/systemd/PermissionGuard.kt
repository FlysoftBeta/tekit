package app.tekit.daemon.systemd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Owns the four permissions the App depends on. The daemon re-applies them on start, every minute
 * and right after Android reports that the App was force-stopped (which silently removes its
 * accessibility service), then the system binds the service again and pulls the App up.
 */
internal class PermissionGuard(
    private val scope: CoroutineScope,
    private val system: SystemContext,
    private val rootd: RootdLink,
) {
    private val accessibilityComponent = "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.EngineerModeActivationService"

    fun start() {
        registerPackageRestartedReceiver()
        scope.launch(Dispatchers.IO) {
            while (true) {
                try {
                    repair()
                } catch (failure: RpcException) {
                    Log.w(TAG, "permission repair failed: ${failure.message}")
                }
                delay(PERIOD_MS)
            }
        }
    }

    suspend fun snapshot(): PermissionSnapshot {
        val appUid = appUid() ?: return PermissionSnapshot(false, false, false, false)
        return PermissionSnapshot(
            accessibility = accessibilityEnabled(),
            activateVpn = activateVpnAllowed(appUid),
            alwaysOnVpn = alwaysOnPackage() == Endpoints.APP_PACKAGE,
            lockdown = alwaysOnLockdown(),
        )
    }

    suspend fun repair(): PermissionSnapshot {
        val appUid = appUid()
        if (appUid == null) {
            return PermissionSnapshot(false, false, false, false)
        }
        rootd.withClient { client ->
            if (!accessibilityEnabled()) {
                val merged = mergeAccessibility(client)
                client.settingsPutSecure("enabled_accessibility_services", merged)
                client.settingsPutSecure("accessibility_enabled", "1")
            }
            if (!activateVpnAllowed(appUid)) {
                client.appOpsSet(Endpoints.APP_PACKAGE, "ACTIVATE_VPN", "allow")
            }
            if (alwaysOnPackage() != Endpoints.APP_PACKAGE) {
                client.settingsPutSecure(Endpoints.SETTING_ALWAYS_ON_VPN_APP, Endpoints.APP_PACKAGE)
            }
            if (!alwaysOnLockdown()) {
                client.settingsPutSecure(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN, "1")
            }
        }
        return snapshot()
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
        false
    }

    private fun alwaysOnPackage(): String? = system.secureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP)

    private fun alwaysOnLockdown(): Boolean {
        val value = system.secureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN) ?: return false
        return value != "0" && value != "false"
    }

    private suspend fun mergeAccessibility(client: RootdClient): String {
        val current = system.secureString("enabled_accessibility_services").orEmpty()
        val entries = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (entries.none { it == accessibilityComponent }) entries += accessibilityComponent
        return entries.joinToString(":")
    }

    private fun registerPackageRestartedReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.data?.schemeSpecificPart != Endpoints.APP_PACKAGE) return
                // Wait for AccessibilityManagerService to persist its removal before overriding it.
                Handler(Looper.getMainLooper()).postDelayed({
                    scope.launch(Dispatchers.IO) {
                        try {
                            repair()
                        } catch (failure: RpcException) {
                            Log.w(TAG, "post-restart permission repair failed: ${failure.message}")
                        }
                    }
                }, RESTART_REPAIR_DELAY_MS)
            }
        }
        val filter = IntentFilter(Intent.ACTION_PACKAGE_RESTARTED).apply { addDataScheme("package") }
        try {
            system.registerReceiver(filter, receiver)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not register the package-restarted receiver", failure)
        }
    }

    private companion object {
        const val TAG = "teksystemd-permissions"
        const val PERIOD_MS = 60_000L
        const val RESTART_REPAIR_DELAY_MS = 300L
    }
}
