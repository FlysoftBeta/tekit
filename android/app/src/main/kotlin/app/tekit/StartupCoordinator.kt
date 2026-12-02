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
 * Brings the VPN up whenever a background start spins the App process up. It is not gated by the
 * activation policy: each background entry point (BOOT_COMPLETED, an always-on VPN start, the
 * accessibility service, the App itself) runs through [Application.onCreate], which calls [start],
 * and the attempt no-ops when a prerequisite is missing, so a missing permission or configuration
 * stays visible in the status surfaces instead of producing retries that hide it.
 *
 * Everything here runs only after the user unlocked the device: directBootAware components may be
 * alive while credential-encrypted storage is still unavailable. teksystemd bring-up is a separate
 * concern owned by [ActivationMonitor].
 */
internal object StartupCoordinator {
    private const val TAG = "StartupCoordinator"
    private const val VPN_RETRY_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnWatchStarted = false

    fun start(context: Context) {
        val application = context.applicationContext
        if (!UnlockState.isUnlocked(application)) {
            Log.i(TAG, "VPN startup is waiting for the user to unlock the device")
            UnlockState.runWhenUnlocked(application) { start(it) }
            return
        }
        if (vpnWatchStarted) return
        vpnWatchStarted = true
        Log.i(TAG, "VPN watch begins")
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
