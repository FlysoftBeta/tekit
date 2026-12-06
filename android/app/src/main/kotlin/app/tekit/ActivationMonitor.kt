package app.tekit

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
import app.tekit.activation.ActivationStep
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

/** The gates the auto activation is allowed under, read fresh on every re-evaluation. */
internal data class ActivationGate(
    /** The user's "允许自动激活" setting. */
    val allowed: Boolean,
    val unlocked: Boolean,
    val everConnected: Boolean,
    val connected: Boolean,
    val accessibilityEnabled: Boolean,
    val keyguardDismissed: Boolean,
    val inFlight: Boolean,
)

/**
 * The auto-activation policy. [everConnected] is what keeps a daemon that dies while this App
 * process is alive from being restarted: once this process has seen a connection, the automatic
 * path never drives the engineering mode again; the user restarts it by hand from the environment
 * screen. A daemon that was never connected in this process is the cold-start case the automatic
 * path exists for.
 */
internal fun decideActivation(gate: ActivationGate): ActivationDecision = when {
    !gate.allowed -> ActivationDecision.SKIP_DISABLED
    !gate.unlocked -> ActivationDecision.SKIP_NOT_UNLOCKED
    gate.everConnected -> ActivationDecision.SKIP_EVER_CONNECTED
    gate.connected -> ActivationDecision.SKIP_CONNECTED
    !gate.accessibilityEnabled -> ActivationDecision.SKIP_NO_ACCESSIBILITY
    !gate.keyguardDismissed -> ActivationDecision.SKIP_LOCKED
    gate.inFlight -> ActivationDecision.SKIP_IN_FLIGHT
    else -> ActivationDecision.PROCEED
}

/**
 * Watches the activation prerequisites and drives [EngineerModeActivation] once when they are all
 * met. teksystemd is not a boot service, so the App is the only component that can bring it up, but
 * only on a fresh process: see [decideActivation].
 *
 * The App cannot bind teksystemd; teksystemd reverse-attaches through [BridgeProvider] on its own
 * poll (`AppBridge`, ~1s). So before driving the disruptive engineering-mode UI the monitor waits a
 * short grace window for that reattach, which keeps a running daemon from being activated a second
 * time. A second `teksystemd daemon` would in any case lose the instance lock and exit, leaving the
 * first daemon in place.
 *
 * Re-evaluation is event driven: the daemon connection, the auto-activation setting, the
 * accessibility setting, the lock screen and any App activity coming to the foreground (the
 * assistant included) each re-run the gates.
 * There is no periodic retry, so a failed activation stays quiet until one of those edges moves
 * again.
 */
internal object ActivationMonitor {
    private const val TAG = "ActivationMonitor"

    /** Covers one AppBridge poll (~1s) plus the attach round-trip. */
    private const val DAEMON_GRACE_MS = 3_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var started = false

    @Volatile
    private var everConnected = false

    @Volatile
    private var inFlight = false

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
                    if (connected) everConnected = true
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
            everConnected = everConnected,
            connected = SystemdConnection.state.value.connected,
            accessibilityEnabled = EngineerModeActivation.isAccessibilityEnabled(app),
            keyguardDismissed = UnlockState.isKeyguardDismissed(app),
            inFlight = inFlight,
        )
        when (val decision = decideActivation(gate)) {
            ActivationDecision.PROCEED -> beginActivation(app)
            else -> Log.i(TAG, "Activation skipped: $decision")
        }
    }

    private fun beginActivation(app: Context) {
        synchronized(lock) {
            if (inFlight) return
            inFlight = true
        }
        scope.launch {
            try {
                Log.i(TAG, "Daemon not connected; waiting ${DAEMON_GRACE_MS}ms for a reattach")
                val reattached = withTimeoutOrNull(DAEMON_GRACE_MS) {
                    SystemdConnection.state.first { it.connected }
                    true
                } == true
                if (reattached) {
                    Log.i(TAG, "The daemon reattached during the grace window; not activating")
                    return@launch
                }
                Log.i(TAG, "Driving the engineering-mode activation")
                withContext(Dispatchers.Main) { EngineerModeActivation.start(app) }
                // Hold inFlight until the activation settles so re-evaluations during the UI
                // driving do not open new grace windows. start() has already left IDLE, so IDLE
                // here means the user cancelled it from the environment screen.
                EngineerModeActivation.state.first {
                    it.step == ActivationStep.DONE ||
                        it.step == ActivationStep.FAILED ||
                        it.step == ActivationStep.IDLE
                }
            } finally {
                synchronized(lock) { inFlight = false }
            }
        }
    }
}

/** A device without a configuration yet behaves like the default configuration. */
private fun AppConfig?.allowsAutoActivation(): Boolean = (this ?: AppConfig()).autoActivation
