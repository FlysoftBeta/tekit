package app.tekit.state

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.BridgeProvider
import app.tekit.EngineerModeActivation
import app.tekit.protocol.AppConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ActivationDecision {
    SKIP_DISABLED,
    SKIP_NOT_UNLOCKED,
    SKIP_EVER_CONNECTED,
    SKIP_CONNECTED,
    SKIP_NO_ACCESSIBILITY,
    SKIP_LOCKED,
    SKIP_IN_FLIGHT,
    PROCEED,
}

/**
 * What the automatic path knows about the daemon in this App process. Only [Fresh] may start an
 * activation; once this process has seen a connection the path never drives the engineering mode
 * again.
 */
internal enum class ActivationPhase {
    /** No connection seen yet and no activation running. */
    Fresh,

    /** An activation attempt is running. */
    Activating,

    /** This process has been connected to a daemon. */
    Seen,
}

/** The transitions of [ActivationPhase]; null where the transition does not apply. */
internal fun ActivationPhase.begin(): ActivationPhase? = if (this == ActivationPhase.Fresh) ActivationPhase.Activating else null

internal fun ActivationPhase.connected(): ActivationPhase = ActivationPhase.Seen

/** The attempt ended; a connection that arrived meanwhile stays seen. */
internal fun ActivationPhase.settled(): ActivationPhase =
    if (this == ActivationPhase.Activating) ActivationPhase.Fresh else this

/** The gates the auto activation is allowed under, read fresh on every re-evaluation. */
internal data class ActivationGate(
    /** The user's "允许自动激活" setting. */
    val allowed: Boolean,
    val unlocked: Boolean,
    val phase: ActivationPhase,
    val connected: Boolean,
    val accessibilityEnabled: Boolean,
    val keyguardDismissed: Boolean,
)

/**
 * The auto-activation policy. [ActivationPhase.Seen] is what keeps a daemon that dies while this App
 * process is alive from being restarted: once this process has seen a connection, the automatic
 * path never drives the engineering mode again; the user restarts it by hand from the environment
 * screen. A daemon that was never connected in this process is the cold-start case the automatic
 * path exists for.
 */
internal fun decideActivation(gate: ActivationGate): ActivationDecision = when {
    !gate.allowed -> ActivationDecision.SKIP_DISABLED
    !gate.unlocked -> ActivationDecision.SKIP_NOT_UNLOCKED
    gate.phase == ActivationPhase.Seen -> ActivationDecision.SKIP_EVER_CONNECTED
    gate.connected -> ActivationDecision.SKIP_CONNECTED
    !gate.accessibilityEnabled -> ActivationDecision.SKIP_NO_ACCESSIBILITY
    !gate.keyguardDismissed -> ActivationDecision.SKIP_LOCKED
    gate.phase == ActivationPhase.Activating -> ActivationDecision.SKIP_IN_FLIGHT
    else -> ActivationDecision.PROCEED
}

/**
 * Watches the activation prerequisites and drives [EngineerModeActivation] once when they are all
 * met. teksystemd is not a boot service, so the App is the only component that can bring it up, but
 * only on a fresh process: see [decideActivation].
 *
 * The App cannot bind teksystemd; teksystemd reverse-attaches through [BridgeProvider]. Before
 * driving the disruptive engineering-mode UI the monitor asks [DaemonLock] whether a daemon holds
 * the instance lock: a holder is asked to attach and waited for, and only an unheld lock means no
 * daemon runs.
 *
 * Re-evaluation is event driven: the daemon connection, the auto-activation setting, the
 * accessibility setting, the lock screen and any App activity coming to the foreground (the
 * assistant included) each re-run the gates.
 * There is no periodic retry, so a failed activation stays quiet until one of those edges moves
 * again.
 */
internal object ActivationMonitor {
    private const val TAG = "ActivationMonitor"

    /** How long a running daemon gets to attach after it was asked to. */
    private const val ATTACH_WAIT_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var started = false

    @Volatile
    private var phase = ActivationPhase.Fresh

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (started) return
            started = true
        }
        UnlockState.runWhenUnlocked(app) { begin(it) }
    }

    private fun begin(app: Context) {
        scope.launch {
            // Re-evaluate on connect/disconnect transitions only; the 5s status poll emits new
            // snapshots while connected, which would add nothing here.
            SystemdConnection.state
                .map { it.connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) synchronized(lock) { phase = phase.connected() }
                    evaluate(app)
                }
        }
        scope.launch {
            ProductRuntime.config
                .map { it.allowsAutoActivation() }
                .distinctUntilChanged()
                .collect { evaluate(app) }
        }
        registerAccessibilityObserver(app)
        registerUserPresentReceiver(app)
        registerActivityResumeCallback(app)
        evaluate(app)
    }

    private fun registerAccessibilityObserver(app: Context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                EngineerModeActivation.refreshEnabled(app)
                evaluate(app)
            }
        }
        try {
            app.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer,
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not observe the accessibility setting", failure)
        }
    }

    private fun registerUserPresentReceiver(app: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_PRESENT) evaluate(app)
            }
        }
        // USER_PRESENT comes from SystemUI, which runs under its own app UID. Below Android 13
        // ContextCompat emulates RECEIVER_NOT_EXPORTED with a signature permission SystemUI does not
        // hold, so the broadcast would never arrive. It is a protected broadcast that no app can
        // send, so the receiver is exported.
        try {
            ContextCompat.registerReceiver(
                app,
                receiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not register the USER_PRESENT receiver", failure)
        }
    }

    private fun registerActivityResumeCallback(app: Context) {
        val application = app as Application
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) = evaluate(app)

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    private fun evaluate(app: Context) {
        val gate = ActivationGate(
            allowed = ProductRuntime.config.value.allowsAutoActivation(),
            unlocked = UnlockState.isUnlocked(app),
            phase = phase,
            connected = SystemdConnection.state.value.connected,
            accessibilityEnabled = EngineerModeActivation.isAccessibilityEnabled(app),
            keyguardDismissed = UnlockState.isKeyguardDismissed(app),
        )
        when (val decision = decideActivation(gate)) {
            ActivationDecision.PROCEED -> beginActivation(app)
            else -> Log.i(TAG, "Activation skipped: $decision")
        }
    }

    private fun beginActivation(app: Context) {
        synchronized(lock) {
            phase = phase.begin() ?: return
        }
        scope.launch {
            try {
                if (daemonIsRunning()) return@launch
                Log.i(TAG, "No daemon holds the instance lock; driving the engineering-mode activation")
                withContext(Dispatchers.Main) { EngineerModeActivation.start(app) }
                // Hold the phase until the activation settles so re-evaluations during the UI
                // driving do not start another one. start() has already left Idle when it
                // runs, so Idle here means the user cancelled it from the environment screen.
                EngineerModeActivation.state.first { !it.running }
            } finally {
                synchronized(lock) { phase = phase.settled() }
            }
        }
    }

    /** Asks a lock holder to attach and waits for it; false means no daemon runs. */
    private suspend fun daemonIsRunning(): Boolean {
        if (!DaemonLock.requestAttach()) return false
        val attached = withTimeoutOrNull(ATTACH_WAIT_MS) {
            SystemdConnection.state.first { it.connected }
            true
        } == true
        if (attached) {
            Log.i(TAG, "The running daemon attached; not activating")
        } else {
            Log.w(TAG, "A daemon holds the instance lock but did not attach within ${ATTACH_WAIT_MS}ms; not activating")
        }
        return true
    }
}

/** A device without a configuration yet behaves like the default configuration. */
private fun AppConfig?.allowsAutoActivation(): Boolean = (this ?: AppConfig()).autoActivation
