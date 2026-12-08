package app.tekit.daemon.core

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the four permissions the App depends on: the accessibility service, AppOps
 * `ACTIVATE_VPN`, the always-on VPN package and lockdown. It also keeps the status-bar VPN icon
 * hidden through SystemUI's `icon_blacklist`; that setting is not a prerequisite of the App and is
 * not part of [PermissionSnapshot].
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
    private sealed interface State {
        class Running(val poller: Job) : State

        /** Stopped for a removal of tekit, a handover or the exit: nothing is written. */
        data object Stopped : State
    }

    /** Held by every write, so a stopped guard has no write left in flight. */
    private val mutex = Mutex()
    private val accessibilityComponent = "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.EngineerModeActivationService"

    /** Guarded by `this`. */
    private var state: State = State.Stopped

    fun start() {
        synchronized(this) {
            if (state is State.Running) return
            state = State.Running(
                scope.launch(Dispatchers.IO) {
                    while (true) {
                        repairQuietly()
                        delay(POLL_MS)
                    }
                },
            )
        }
    }

    /** Stops polling and waits for a write in flight; repair requests then only report. */
    suspend fun stop() {
        val running = synchronized(this) {
            val current = state
            state = State.Stopped
            current as? State.Running
        }
        running?.poller?.cancelAndJoin()
        mutex.withLock { }
    }

    private fun running(): Boolean = synchronized(this) { state is State.Running }

    /**
     * Undoes what the guard keeps for the App: the accessibility service, always-on VPN, lockdown
     * and the hidden VPN icon. The App's AppOps grant goes with its package. Call [stop] first, or
     * the next poll writes everything back.
     */
    suspend fun restore() = mutex.withLock {
        val services = system.secureString("enabled_accessibility_services").orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (accessibilityComponent in services) {
            val remaining = services - accessibilityComponent
            system.putSecureString("enabled_accessibility_services", remaining.joinToString(":"))
            if (remaining.isEmpty()) system.putSecureString("accessibility_enabled", "0")
        }
        if (alwaysOnPackage() == Endpoints.APP_PACKAGE) {
            system.putSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN, "0")
            system.clearSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP)
        }
        showVpnIcon(system.secureString(SETTING_ICON_BLACKLIST))?.let {
            system.putSecureString(SETTING_ICON_BLACKLIST, it)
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

    /** The App's repair request; a stopped guard (tekit is being uninstalled) only reports. */
    suspend fun repair(): PermissionSnapshot = mutex.withLock {
        if (!running() || !UserUnlock.isUnlocked(system)) return snapshot()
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
        hideVpnIcon(system.secureString(SETTING_ICON_BLACKLIST))?.let {
            system.putSecureString(SETTING_ICON_BLACKLIST, it)
        }
        snapshot()
    }

    /** Null only while the App is not installed; any other failure reaches the caller. */
    private fun appUid(): Int? = try {
        Framework.packageUid(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        if (failure.code != ErrorCode.NOT_FOUND) throw failure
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
        Log.w(TAG, "could not read the ACTIVATE_VPN app op: ${failure.describe()}")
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
            Log.w(TAG, "permission repair failed: ${failure.describe()}")
        }
    }

    internal companion object {
        private const val SETTING_ICON_BLACKLIST = "icon_blacklist"
        private const val VPN_ICON_SLOT = "vpn"

        /** SystemUI's blacklist when the setting is unset; writing the setting replaces it. */
        private const val DEFAULT_ICON_BLACKLIST = "rotate,headset"

        /** The blacklist with the VPN slot added, or null when it is already hidden. */
        internal fun hideVpnIcon(current: String?): String? {
            val entries = (current ?: DEFAULT_ICON_BLACKLIST)
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (VPN_ICON_SLOT in entries) return null
            return (entries + VPN_ICON_SLOT).joinToString(",")
        }

        /** The blacklist without the VPN slot, or null when it is not hidden. */
        internal fun showVpnIcon(current: String?): String? {
            val entries = current?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return null
            if (VPN_ICON_SLOT !in entries) return null
            return (entries - VPN_ICON_SLOT).joinToString(",")
        }

        private val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            activateVpn = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
        private const val TAG = "teksystemd-permissions"
        private const val POLL_MS = 10_000L
    }
}
