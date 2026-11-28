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
            UnlockState.runWhenUnlocked(application) { start(it) }
            return
        }
        StorageMigration.run(application)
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

    /** Drives the engineering-mode activation; safe to call on every resume. */
    private fun activate(context: Context) {
        EngineerModeActivation.refreshEnabled(context)
        if (SystemdConnection.state.value.connection is Connection.Connected) return
        if (!EngineerModeActivation.state.value.accessibilityEnabled) return
        EngineerModeActivation.start(context)
    }

    private suspend fun startVpnIfReady(context: Context) {
        if (VpnController.state.value !is VpnState.Stopped) return
        if (VpnController.consentIntent(context) != null) return
        val config = ProductRuntime.config.value ?: return
        if (config.mitm.certs.isEmpty()) return
        if (!profileValid(context)) return
        VpnController.start(context)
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
