package app.tekit

import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.tekit.mihomo.MihomoCore
import app.tekit.protocol.describe
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.CrossProfileVpnState
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Arms local VPN recovery and Companion activation after the Android user unlocks. */
internal object StartupCoordinator {
    private const val TAG = "StartupCoordinator"
    private const val RETRY_MS = 5_000L
    private const val CONFIG_WAIT_MS = 200L
    private const val MAX_FAILURE_BACKOFF_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val vpnChanges = Channel<Unit>(Channel.CONFLATED)
    private val forwarderLock = Mutex()

    private var started = false

    // The local role's watch and its serialized retries update this timing state.
    private var lastSkipReason: String? = null
    private var lastProfile: String? = null
    private var lastProfileValid = false
    private var failureBackoffMs = 0L
    private var nextStartAttemptAt = 0L

    /** Arms the resolved role's startup tracks once per App process; repeated calls are no-ops. */
    fun start(context: Context, runtime: ProductRuntime) {
        val tracks = StartupTracks.of(runtime.role)
        if (tracks.isEmpty()) return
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
                StartupTrack.FORWARDER_VPN in tracks -> {
                    scope.launch {
                        combine(CrossProfileVpnSession.state, CrossProfileVpnSession.vpnWanted) { session, wanted ->
                            session to wanted
                        }.collect { onVpnIntentChanged() }
                    }
                    scope.launch { watchForwarder(unlocked) }
                }
                else -> Unit
            }
        }
    }

    fun onVpnIntentChanged() {
        vpnChanges.trySend(Unit)
    }

    private suspend fun watchCoreVpn(context: Context, runtime: ProductRuntime) {
        val policy = ProfileVpnPolicy(context)
        while (true) {
            try {
                runtime.withVpnIntent { wanted -> reconcileCore(context, policy, wanted) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not reconcile the work-profile VPN: ${failure.describe()}", failure)
            } catch (failure: LinkageError) {
                Log.e(TAG, "could not load the VPN kernel while checking", failure)
            }
            val wait = if (runtime.configLoaded) RETRY_MS else CONFIG_WAIT_MS
            if (withTimeoutOrNull(wait) { vpnChanges.receive() } != null) resetFailureBackoff()
        }
    }

    private suspend fun watchForwarder(context: Context) {
        val policy = ProfileVpnPolicy(context)
        while (true) {
            try {
                forwarderLock.withLock { reconcileForwarder(context, policy) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not reconcile the main-user VPN: ${failure.describe()}", failure)
            }
            if (withTimeoutOrNull(RETRY_MS) { vpnChanges.receive() } != null) {
                forwarderLock.withLock { resetFailureBackoff() }
            }
        }
    }

    /** Retries the same Companion policy and service operation from the foreground UI. */
    suspend fun retryForwarder(context: Context) {
        forwarderLock.withLock {
            resetFailureBackoff()
            reconcileForwarder(context, ProfileVpnPolicy(context))
        }
    }

    private fun reconcileCore(context: Context, policy: ProfileVpnPolicy, wanted: Boolean) {
        val live = VpnStartupPolicy.isLive(VpnController.state.value)
        if (!wanted) {
            applyDisabledPolicy(context, policy, live)
            resetFailureBackoff()
            return
        }
        val readiness = policy.readiness()
        if (readiness != ProfileVpnReadiness.READY && live) {
            VpnController.stop(context)
            resetFailureBackoff()
            return
        }
        if (readiness != ProfileVpnReadiness.READY && policy.enable() != ProfileVpnReadiness.READY) {
            skip("Android VPN policy or authorization is not ready")
            return
        }
        if (VpnStartupPolicy.isLive(VpnController.state.value)) {
            resetFailureBackoff()
            return
        }
        if (SystemClock.elapsedRealtime() < nextStartAttemptAt) {
            skip("waiting before retrying a failed start")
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

    private fun reconcileForwarder(context: Context, policy: ProfileVpnPolicy) {
        val paired = CrossProfileVpnSession.state.value == CrossProfileVpnState.Connected
        val wanted = CrossProfileVpnSession.vpnWanted.value.takeIf { paired }
        val state = VpnController.state.value
        val readiness = if (wanted == true) policy.readiness() else null
        val action = VpnStartupPolicy.followForwarder(
            wanted = wanted,
            androidAllowsVpn = readiness == ProfileVpnReadiness.READY,
            sessionConnected = paired,
            state = state,
        )
        if (wanted == false) {
            if (confirmedCompanionIntent(false)) {
                applyDisabledPolicy(context, policy, action == ForwarderAction.STOP)
                resetFailureBackoff()
            }
            return
        }
        if (action == ForwarderAction.STOP) {
            resetFailureBackoff()
            VpnController.stop(context)
            return
        }
        if (wanted != true || !confirmedCompanionIntent(true)) return
        val ready = readiness == ProfileVpnReadiness.READY || policy.enable() == ProfileVpnReadiness.READY
        val afterPolicy = VpnStartupPolicy.followForwarder(true, ready, true, VpnController.state.value)
        if (VpnStartupPolicy.isLive(VpnController.state.value)) {
            resetFailureBackoff()
        } else if (afterPolicy == ForwarderAction.START &&
            SystemClock.elapsedRealtime() >= nextStartAttemptAt && confirmedCompanionIntent(true)
        ) {
            armRetry()
            VpnController.start(context)
        }
    }

    private fun confirmedCompanionIntent(wanted: Boolean): Boolean =
        CrossProfileVpnSession.state.value == CrossProfileVpnState.Connected &&
            CrossProfileVpnSession.vpnWanted.value == wanted

    private fun applyDisabledPolicy(context: Context, policy: ProfileVpnPolicy, live: Boolean) {
        try {
            policy.disable()
        } finally {
            if (live) VpnController.stop(context)
        }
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
