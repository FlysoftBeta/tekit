package app.tekit

import android.content.Context
import android.util.Log
import app.tekit.mihomo.MihomoCore
import app.tekit.protocol.describe
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Brings the VPN up whenever the App process starts, after the first unlock.
 *
 * The App is the only component that can start the VPN: the VPN service lives in the App process,
 * and a reboot does not restart it. Every App main-process start arms this coordinator; it waits
 * for the unlock, then re-checks the prerequisites every [RETRY_MS] because the VPN consent and the
 * profile file change without a callback here.
 *
 * A missing prerequisite is logged once per reason. The watch belongs to the process and stops only
 * with it.
 *
 * The daemon activation is a separate startup track: [ActivationController.autoStart] is requested
 * on the same unlock edge and from its accessibility service connection.
 */
internal object StartupCoordinator {
    private const val TAG = "StartupCoordinator"
    private const val RETRY_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var started = false

    // The watch coroutine is the only writer of the fields below.
    private var lastSkipReason: String? = null
    private var lastProfile: String? = null
    private var lastProfileValid = false

    /** Arms the startup track once per App process; repeated calls are no-ops. */
    fun start(context: Context, runtime: ProductRuntime) {
        val application = context.applicationContext
        synchronized(lock) {
            if (started) return
            started = true
        }
        UnlockState.runWhenUnlocked(application) { unlocked ->
            ActivationController.autoStart()
            scope.launch { watch(unlocked, runtime) }
        }
    }

    private suspend fun watch(context: Context, runtime: ProductRuntime) {
        Log.i(TAG, "VPN startup watch begins")
        while (true) {
            try {
                startVpnIfReady(context, runtime)
            } catch (failure: Exception) {
                Log.w(TAG, "could not evaluate the VPN prerequisites: ${failure.describe()}", failure)
            } catch (failure: LinkageError) {
                Log.e(TAG, "could not load the VPN kernel while checking", failure)
            }
            delay(RETRY_MS)
        }
    }

    private fun startVpnIfReady(context: Context, runtime: ProductRuntime) {
        if (VpnController.state.value !is VpnState.Stopped) {
            skip("the VPN is not stopped")
            return
        }
        if (VpnController.consentIntent(context) != null) {
            skip("the system still requires VPN consent")
            return
        }
        if (!runtime.configLoaded) {
            skip("the App config is not loaded yet")
            return
        }
        val store = ProfileStore(context)
        val text = try {
            store.read()
        } catch (failure: IOException) {
            Log.w(TAG, "could not read the mihomo profile: ${failure.describe()}", failure)
            skip("the mihomo profile cannot be read")
            return
        }
        if (!profileValid(store, text)) {
            skip("the mihomo profile is invalid")
            return
        }
        lastSkipReason = null
        Log.i(TAG, "starting the VPN")
        VpnController.start(context)
    }

    /** Validates [text] and caches the outcome, so a stable profile is parsed only once. */
    private fun profileValid(store: ProfileStore, text: String): Boolean {
        if (lastProfile == text) return lastProfileValid
        val valid = try {
            MihomoCore.validate(store.homeDir.absolutePath, text) == null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not validate the mihomo profile: ${failure.describe()}", failure)
            false
        } catch (failure: LinkageError) {
            Log.e(TAG, "could not load the mihomo kernel for validation", failure)
            false
        }
        lastProfile = text
        lastProfileValid = valid
        return valid
    }

    private fun skip(reason: String) {
        if (lastSkipReason == reason) return
        lastSkipReason = reason
        Log.i(TAG, "VPN not started: $reason")
    }
}
