package app.tekit

import android.content.Context
import android.os.SystemClock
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
 * Brings the VPN up on startup for the roles that own the VPN watch, after the first unlock, as
 * long as the user wants it.
 *
 * The App is the only component that can start the VPN: the VPN service lives in the App process,
 * and a reboot does not restart it. Every eligible App main-process start arms this coordinator; it
 * waits for the unlock, then re-checks the prerequisites every [RETRY_MS] because the VPN consent
 * and the profile file change without a callback here.
 *
 * The user intent ([ProductRuntime.vpnWanted]) is authoritative: only the Network page's switch
 * clears it, and a system revocation does not. A transient start failure is retried with
 * exponential backoff while the intent stays on. A missing prerequisite is logged once per reason.
 *
 * The daemon activation is a separate startup track: [ActivationController.start] arms it here, and
 * [ActivationController.autoActivate] checks its own conditions. Phase 3B role gating applies the
 * same runtime role: Primary and Unsupported start neither track, Companion starts only the VPN
 * watch, and Console arms both.
 */
internal object StartupCoordinator {
    private const val TAG = "StartupCoordinator"
    private const val RETRY_MS = 5_000L
    private const val CONFIG_WAIT_MS = 200L
    private const val MAX_FAILURE_BACKOFF_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var started = false

    // The watch coroutine is the only writer of the fields below.
    private var lastSkipReason: String? = null
    private var lastProfile: String? = null
    private var lastProfileValid = false
    private var failureBackoffMs = 0L
    private var nextStartAttemptAt = 0L

    /** Arms the role's startup track once per App process; repeated calls are no-ops. */
    fun start(context: Context, runtime: ProductRuntime) {
        val application = context.applicationContext
        val role = runtime.role
        if (role == RuntimeRole.PRIMARY || role == RuntimeRole.UNSUPPORTED) return
        synchronized(lock) {
            if (started) return
            started = true
        }
        if (role == RuntimeRole.CONSOLE) {
            ActivationController.start()
        }
        UnlockState.runWhenUnlocked(application) { unlocked ->
            if (role == RuntimeRole.CONSOLE) {
                ActivationController.autoActivate()
            }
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
            // The state load is asynchronous; do not add a whole retry interval to the startup.
            delay(if (runtime.configLoaded) RETRY_MS else CONFIG_WAIT_MS)
        }
    }

    private fun startVpnIfReady(context: Context, runtime: ProductRuntime) {
        if (!runtime.configLoaded) {
            skip("the App config is not loaded yet")
            return
        }
        if (!runtime.vpnWanted) {
            skip("the user stopped the VPN")
            return
        }
        val state = VpnController.state.value
        if (state is VpnState.Running || state is VpnState.Starting) {
            resetFailureBackoff()
            skip("the VPN is already ${state.javaClass.simpleName}")
            return
        }
        if (SystemClock.elapsedRealtime() < nextStartAttemptAt) {
            skip("waiting before retrying a failed start")
            return
        }
        // A failed start keeps its state and an exception keeps the VPN stopped; neither resets the
        // backoff, which only a reached Running/Starting state does.
        if (VpnController.consentIntent(context) != null) {
            skip("the system still requires VPN consent")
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
        armRetry()
        Log.i(TAG, "starting the VPN")
        VpnController.start(context)
    }

    /**
     * Arms the delay before the next start attempt. It is armed on every attempt, so a service that
     * keeps failing or refuses to start is retried with growing backoff instead of every tick.
     */
    private fun armRetry() {
        failureBackoffMs =
            if (failureBackoffMs <= 0L) {
                RETRY_MS
            } else {
                (failureBackoffMs * 2).coerceAtMost(MAX_FAILURE_BACKOFF_MS)
            }
        nextStartAttemptAt = SystemClock.elapsedRealtime() + failureBackoffMs
    }

    private fun resetFailureBackoff() {
        failureBackoffMs = 0L
        nextStartAttemptAt = 0L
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
