package app.tekit

import android.content.Context
import android.util.Log
import app.tekit.mihomo.MihomoCore
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Starts the two independent prerequisites once per App process: the eng activation that brings
 * teksystemd up and the VPN. Each one runs only when its prerequisites are already satisfied, so a
 * missing permission or configuration stays visible in the status surfaces instead of producing
 * retries that hide it.
 *
 * Everything here runs only after the user unlocked the device: directBootAware components may be
 * alive while credential-encrypted storage (and the system user state activation depends on) is
 * still unavailable.
 */
internal object StartupCoordinator {
    private const val TAG = "StartupCoordinator"
    private const val VPN_RETRY_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnWatchStarted = false

    fun start(context: Context) {
        val application = context.applicationContext
        if (!UnlockState.isUnlocked(application)) {
            Log.i(TAG, "Startup is waiting for the user to unlock the device")
            UnlockState.runWhenUnlocked(application) { start(it) }
            return
        }
        Log.i(TAG, "Startup begins")
        activate(application)
        if (vpnWatchStarted) return
        vpnWatchStarted = true
        scope.launch {
            while (true) {
                try {
                    startVpnIfReady(application)
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not evaluate the VPN prerequisites", failure)
                }
                delay(VPN_RETRY_MS)
            }
        }
    }

    /**
     * Drives the engineering-mode activation; safe to call on every resume. The engineering-mode
     * activity would open behind a showing lock screen and the automation would time out on the
     * lock screen's window, so the activation waits until the lock screen is dismissed.
     */
    private fun activate(context: Context) {
        if (!UnlockState.isKeyguardDismissed(context)) {
            Log.i(TAG, "Activation is waiting for the lock screen to be dismissed")
            UnlockState.runWhenKeyguardDismissed(context) { activate(it) }
            return
        }
        EngineerModeActivation.refreshEnabled(context)
        val connected = SystemdConnection.state.value.connection is Connection.Connected
        val accessibilityEnabled = EngineerModeActivation.state.value.accessibilityEnabled
        Log.i(TAG, "Activation: daemonConnected=$connected accessibilityEnabled=$accessibilityEnabled")
        if (connected) return
        if (!accessibilityEnabled) return
        EngineerModeActivation.start(context)
    }

    private suspend fun startVpnIfReady(context: Context) {
        if (VpnController.state.value !is VpnState.Stopped) {
            logVpnSkip("the VPN is not in the stopped state")
            return
        }
        if (VpnController.consentIntent(context) != null) {
            logVpnSkip("the system still requires VPN consent")
            return
        }
        if (ProductRuntime.config.value == null) {
            logVpnSkip("the device config is missing")
            return
        }
        if (!profileValid(context)) {
            logVpnSkip("the mihomo profile is missing or invalid")
            return
        }
        lastVpnSkip = null
        Log.i(TAG, "Starting the VPN")
        VpnController.start(context)
    }

    private var lastVpnSkip: String? = null

    private fun logVpnSkip(reason: String) {
        if (lastVpnSkip == reason) return
        lastVpnSkip = reason
        Log.i(TAG, "VPN not started: $reason")
    }

    @Volatile
    private var validatedProfile: String? = null

    @Volatile
    private var validationResult = false

    private suspend fun profileValid(context: Context): Boolean = withContext(Dispatchers.IO) {
        val store = ProfileStore(context)
        val text = try {
            store.read()
        } catch (failure: java.io.IOException) {
            Log.w(TAG, "Could not read the mihomo profile", failure)
            return@withContext false
        }
        if (text == validatedProfile) return@withContext validationResult
        val valid = try {
            MihomoCore.validate(store.homeDir.absolutePath, text) == null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not validate the mihomo profile", failure)
            false
        } catch (failure: LinkageError) {
            Log.e(TAG, "Could not load the mihomo kernel", failure)
            false
        }
        validatedProfile = text
        validationResult = valid
        valid
    }
}
