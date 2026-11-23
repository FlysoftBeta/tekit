package app.tekit

import android.content.Context
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Starts the two independent prerequisites once per App process: eng activation and the VPN. Each
 * one runs only when its prerequisites are already satisfied, so a missing permission or
 * configuration stays visible in the status surfaces instead of producing retries.
 */
internal object StartupCoordinator {
    private const val CONFIG_WAIT_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val application = context.applicationContext
        activateEng(application)
        startVpn(application)
    }

    private fun activateEng(context: Context) {
        EngineerModeActivation.refreshEnabled(context)
        if (EngConnection.state.value.connection is Connection.Connected) return
        if (!EngineerModeActivation.state.value.accessibilityEnabled) return
        EngineerModeActivation.start(context)
    }

    private fun startVpn(context: Context) {
        if (VpnController.state.value !is VpnState.Stopped) return
        if (VpnController.consentIntent(context) != null) return
        scope.launch {
            // The configuration may still be adopting from eng when the UI first composes.
            val config = withTimeoutOrNull(CONFIG_WAIT_MS) {
                ProductRuntime.config.first { it != null }
            } ?: return@launch
            if (!VpnSetupCheck.check(context, config).ready) return@launch
            if (VpnController.state.value !is VpnState.Stopped) return@launch
            VpnController.start(context)
        }
    }
}
