package app.tekit

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import app.tekit.mihomo.MihomoCore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import app.tekit.vpn.ForwarderBackhaul
import app.tekit.vpn.ForwarderBackhaulRegistry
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
 * Runs the startup tracks of the resolved role after the first unlock.
 *
 * The Primary runs the core VPN watch. The App is the only component that can start its VPN
 * service: the service lives in the App process, and a reboot does not restart it. The watch waits
 * for the unlock, then re-checks the prerequisites every [RETRY_MS] because the VPN consent and
 * the profile file change without a callback here.
 *
 * The Primary's persisted user intent ([ProductRuntime.vpnWanted]) is authoritative: only the
 * Network page's switch clears it, and a system revocation does not. A transient start failure is
 * retried with exponential backoff while the intent stays on. A missing prerequisite is logged once
 * per reason.
 *
 * The Companion runs the daemon activation track and the forwarder follow watch.
 * [ActivationController.start] arms the daemon death listener, and
 * [ActivationController.autoActivate] checks the main-user auto-activation mirror, the daemon,
 * managed-profile target, boot suppression and attempt conditions itself. The forwarder watch
 * reads the primary user's `Settings.Secure.always_on_vpn_app` and the attached daemon: while the
 * daemon is available, the setting selects this package and the App holds VPN consent, it starts
 * the service unless one is Running/Starting; when it selects another package or none, or the
 * daemon disappears, it stops a live service. The service state, including a system-started
 * forwarder, is the only local state the watch reads. The accessibility service triggers the
 * automatic activation again when it connects or the user presents the device.
 *
 * Unsupported starts no track.
 */
internal object StartupCoordinator {
    private const val TAG = "StartupCoordinator"
    private const val ALWAYS_ON_VPN_APP = "always_on_vpn_app"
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

    /** Arms the resolved role's startup tracks once per App process; repeated calls are no-ops. */
    fun start(context: Context, runtime: ProductRuntime) {
        val tracks = StartupTracks.of(runtime.role)
        if (tracks.isEmpty()) return
        if (StartupTrack.FORWARDER_VPN in tracks) {
            ForwarderBackhaulRegistry.backhaul =
                ForwarderBackhaul { DaemonRegistry.isConnected() }
        }
        val application = context.applicationContext
        synchronized(lock) {
            if (started) return
            started = true
        }
        if (StartupTrack.ACTIVATION in tracks) ActivationController.start()
        UnlockState.runWhenUnlocked(application) { unlocked ->
            if (StartupTrack.ACTIVATION in tracks) ActivationController.autoActivate()
            when {
                StartupTrack.CORE_VPN in tracks ->
                    scope.launch { watchCoreVpn(unlocked, runtime) }
                StartupTrack.FORWARDER_VPN in tracks ->
                    scope.launch { watchForwarder(unlocked) }
                else -> Unit
            }
        }
    }

    private suspend fun watchCoreVpn(context: Context, runtime: ProductRuntime) {
        Log.i(TAG, "VPN core startup watch begins")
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

    private suspend fun watchForwarder(context: Context) {
        Log.i(TAG, "forwarder follow watch begins")
        while (true) {
            try {
                followForwarder(context)
            } catch (failure: Exception) {
                Log.w(TAG, "could not evaluate the always-on VPN setting: ${failure.describe()}", failure)
            } catch (failure: LinkageError) {
                Log.e(TAG, "could not load the forwarder VPN state", failure)
            }
            delay(RETRY_MS)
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
     * One forwarder follow tick. The primary user's always-on VPN package, the daemon backhaul and
     * the service state are read here; the local VPN intent and the local mihomo profile are not
     * part of this decision.
     */
    private fun followForwarder(context: Context) {
        val alwaysOn = Settings.Secure.getString(
            context.contentResolver,
            ALWAYS_ON_VPN_APP,
        )
        val selected = alwaysOn == Endpoints.APP_PACKAGE
        val consentPending = selected && VpnController.consentIntent(context) != null
        val state = VpnController.state.value
        val daemonAvailable = ForwarderBackhaulRegistry.backhaul.isAvailable()
        when (
            VpnStartupPolicy.followForwarder(
                appPackage = Endpoints.APP_PACKAGE,
                alwaysOnPackage = alwaysOn,
                consentPending = consentPending,
                state = state,
                daemonAvailable = daemonAvailable,
            )
        ) {
            ForwarderAction.START -> {
                lastSkipReason = null
                Log.i(TAG, "starting the forwarder VPN")
                VpnController.start(context)
            }
            ForwarderAction.STOP -> {
                lastSkipReason = null
                Log.i(TAG, "stopping the forwarder VPN")
                VpnController.stop(context)
            }
            ForwarderAction.NONE -> skipForwarder(alwaysOn, consentPending, daemonAvailable, state)
        }
    }

    private fun skipForwarder(
        alwaysOn: String?,
        consentPending: Boolean,
        daemonAvailable: Boolean,
        state: VpnState,
    ) {
        val reason = when {
            !daemonAvailable -> "the daemon backhaul is not connected"
            alwaysOn == Endpoints.APP_PACKAGE && consentPending ->
                "the system still requires VPN consent"
            VpnStartupPolicy.isLive(state) ->
                "the forwarder VPN is already ${state.javaClass.simpleName}"
            else -> "the primary user's always-on VPN does not select this App"
        }
        skip(reason)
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
