package app.tekit.companion

import android.app.Application
import android.os.SystemClock
import app.tekit.EngineerModeActivationService
import app.tekit.MainProcessRuntime
import app.tekit.RuntimeRole
import app.tekit.companion.activation.ActivationController
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry
import app.tekit.permissions.VpnPolicyRecovery
import app.tekit.permissions.attachedVpnPolicy
import app.tekit.protocol.Methods
import app.tekit.sharing.CompanionProfileConnection
import app.tekit.sharing.CompanionStatusSharing
import app.tekit.sharing.PrimaryPreferenceSync
import app.tekit.sharing.ProfileStatusAccess
import app.tekit.vpn.VpnProcessMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Owns the Companion connection and starts the services that use it. */
internal class CompanionRuntime(private val application: Application) : MainProcessRuntime {
    override val role: RuntimeRole get() = RuntimeRole.COMPANION

    private val statusAccess = ProfileStatusAccess(application)
    private val preferenceSync = PrimaryPreferenceSync(
        now = SystemClock::elapsedRealtime,
        accessibilityConnected = { EngineerModeActivationService.isConnected() },
    )
    val livePrimaryPreferences get() = preferenceSync.preferences
    val statusSharing = CompanionStatusSharing(application, statusAccess, preferenceSync)
    val profileConnection = CompanionProfileConnection(application, statusAccess, statusSharing)
    private val vpnPolicy = CompanionVpnPolicy(application)
    val vpnStartup = CompanionVpnStartup(
        preferenceSync,
        VpnPolicyRecovery(
            read = vpnPolicy::readiness,
            readyDaemon = {
                attachedVpnPolicy(Methods.MainUserVpnPolicy, DaemonRegistry.attachment()) { attachment ->
                    DaemonClient(attachment = { attachment })
                }
            },
        ),
    )

    fun start() {
        VpnProcessMode.installForwarder(profileConnection, vpnPolicy::isReady)
        profileConnection.monitor()
        ActivationController.start(application)
        vpnStartup.start(application)
    }

    fun liveConnection() = preferenceSync.liveConnection()

    override fun onManagementLost() = profileConnection.onManagementLost()

    suspend fun openPrimaryDock(): Boolean {
        val primary = liveConnection() ?: return false
        return withContext(Dispatchers.IO) { primary.openDock() }
    }
}
