package app.tekit

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.annotation.StringRes
import app.tekit.activation.AccessibilityUiNode
import app.tekit.activation.ActivationStep
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.RootSource
import app.tekit.activation.UiNode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import app.tekit.protocol.describe
import app.tekit.state.SystemdConnection
import app.tekit.state.connected
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where one activation is. */
internal sealed interface ActivationSession {
    data object Idle : ActivationSession

    /** The automator drives the engineering-mode UI and is at [step]. */
    data class Driving(val step: ActivationStep) : ActivationSession

    /** The start command ran; waiting for teksystemd to attach. */
    data object AwaitingDaemon : ActivationSession

    data object Done : ActivationSession

    data class Failed(val message: String) : ActivationSession
}

internal data class ActivationState(
    val session: ActivationSession = ActivationSession.Idle,
    val accessibilityEnabled: Boolean = false,
) {
    val running: Boolean
        get() = session is ActivationSession.Driving || session == ActivationSession.AwaitingDaemon
}

/**
 * Drives the SPRD engineering-mode UI with an AccessibilityService. The App cannot start the
 * daemon directly; the engineering mode exposes a shell that runs a command as the privileged
 * user, and the only supported entry point is its UI. The UI steps are shared with tekadbd through
 * [EngineerModeAutomator]; this object only supplies the AccessibilityService node source.
 *
 * Everything here runs on the main thread: the accessibility callbacks, the UI and the pump.
 */
internal object EngineerModeActivation {
    private const val ENGINEER_PACKAGE = "com.sprd.engineermode"
    private const val ENGINEER_ACTIVITY = "$ENGINEER_PACKAGE.EngineerModeActivity"
    private const val TIMEOUT_MS = 30_000L
    private const val TAP_DURATION_MS = 50L

    private val mutableState = MutableStateFlow(ActivationState())
    val state: StateFlow<ActivationState> = mutableState.asStateFlow()

    /** The resources of the activation in progress; null while none runs. */
    private class Run(val automator: EngineerModeAutomator, val deadline: Long) {
        var pump: Job? = null
    }

    private var context: Context? = null
    private var service: AccessibilityService? = null
    private var run: Run? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // A full-screen touchable overlay hides the engineering-mode UI from the user while it is
    // driven and blocks stray touches. It lives only for the duration of one activation.
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val blockTouchesAgain = Runnable { setOverlayPassThrough(false) }

    private val rootSource = object : RootSource {
        override fun activeRoot(): UiNode? =
            service?.rootInActiveWindow?.let { AccessibilityUiNode(it) }

        override fun pressHome(): Boolean =
            service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) == true

        /** Engineering-mode list rows are not clickable; an accessibility service may inject taps. */
        override fun tap(x: Int, y: Int): Boolean {
            val current = service ?: return false
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS))
                .build()
            // The overlay is on top and touchable, so an injected tap would land on it instead of
            // the engineering-mode UI. Let it pass through while taps are being injected, and block
            // touches again shortly after the last one (the overlay flag update is asynchronous, so
            // staying through this phase is what makes the tap land; the automator retries ticks).
            mainHandler.removeCallbacks(blockTouchesAgain)
            setOverlayPassThrough(true)
            val dispatched = current.dispatchGesture(gesture, null, null)
            mainHandler.postDelayed(blockTouchesAgain, OVERLAY_PASSTHROUGH_MS)
            return dispatched
        }
    }

    fun refreshEnabled(context: Context) {
        this.context = context.applicationContext
        val enabled = isAccessibilityEnabled(context)
        mutableState.value = mutableState.value.copy(accessibilityEnabled = enabled)
    }

    fun start(context: Context) {
        val app = context.applicationContext
        this.context = app
        refreshEnabled(app)
        Log.i(TAG, "Activation requested, accessibilityEnabled=${isAccessibilityEnabled(app)}")
        if (!isAccessibilityEnabled(app)) {
            fail(app.getString(R.string.activation_need_accessibility))
            return
        }
        if (run != null) {
            Log.i(TAG, "Activation is already running")
            return
        }
        val intent = engineerModeIntent().addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (app.packageManager.resolveActivity(intent, 0) == null) {
            fail(app.getString(R.string.activation_no_engineer_mode))
            return
        }
        val started = Run(
            EngineerModeAutomator(rootSource, Endpoints.ENGINEER_DAEMON_COMMAND),
            System.currentTimeMillis() + TIMEOUT_MS,
        )
        run = started
        started.automator.start()
        publish(ActivationStep.OPENING_ENGINEER_MODE)
        showOverlay()
        Log.i(TAG, "Opening the engineering mode")
        launchEngineerMode(app, intent)
        started.pump = CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            awaitAutomation(app, started)
        }
    }

    /** Opens the engineering mode for the user to run the start command by hand. */
    fun openEngineerMode(context: Context) {
        val app = context.applicationContext
        try {
            app.startActivity(engineerModeIntent())
        } catch (failure: ActivityNotFoundException) {
            fail(app.getString(R.string.activation_no_engineer_mode))
        }
    }

    private fun engineerModeIntent(): Intent =
        Intent().setComponent(ComponentName(ENGINEER_PACKAGE, ENGINEER_ACTIVITY)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun cancel() {
        end(ActivationSession.Idle)
    }

    internal fun attach(service: AccessibilityService) {
        this.service = service
        refreshEnabled(service)
        Log.i(TAG, "Accessibility service connected, accessibilityEnabled=${isAccessibilityEnabled(service)}")
        if (run != null) {
            showOverlay()
            tickSafely()
        }
    }

    internal fun detach(service: AccessibilityService) {
        if (this.service === service) {
            hideOverlay()
            this.service = null
        }
        refreshEnabled(service)
    }

    internal fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (mutableState.value.session !is ActivationSession.Driving) return
        val step = run?.automator?.currentStep ?: return
        if (step != ActivationStep.OPENING_ENGINEER_MODE &&
            step != ActivationStep.DEBUG_LOG &&
            step != ActivationStep.ADB_SHELL &&
            step != ActivationStep.COMMAND
        ) {
            return
        }
        tickSafely()
    }

    private suspend fun awaitAutomation(app: Context, started: Run) {
        while (started.automator.currentStep != ActivationStep.DONE) {
            if (System.currentTimeMillis() > started.deadline) {
                fail(app.getString(R.string.activation_timeout, app.getString(started.automator.currentStep.messageRes())))
                return
            }
            tickSafely()
            delay(TICK_MS)
        }
        awaitDaemon(app, started)
    }

    private suspend fun awaitDaemon(app: Context, started: Run) {
        mutableState.value = mutableState.value.copy(session = ActivationSession.AwaitingDaemon)
        val connected = withTimeoutOrNull(TIMEOUT_MS) {
            SystemdConnection.state.first { it.connected }
            true
        } == true
        if (run !== started) return
        if (connected) {
            Log.i(TAG, "The daemon connected after the activation")
            // The overlay still covers the screen while the task closes.
            closeEngineerMode()
            end(ActivationSession.Done)
        } else {
            fail(app.getString(R.string.activation_eng_timeout))
        }
    }

    /**
     * Closes the engineering-mode task through the system recents API (removeTask, the same path as
     * swiping its card away), not a force stop. Done while the overlay still covers the screen, so
     * when the cover comes down the user lands back where they were instead of on the engineering
     * shell. A failure here does not fail the activation.
     */
    private suspend fun closeEngineerMode() {
        try {
            val tasks = SystemdConnection.call(Methods.SystemdRecentTasks, Unit).tasks
            for (task in tasks) {
                if (task.packageName != ENGINEER_PACKAGE) continue
                Log.i(TAG, "Closing the engineering-mode task ${task.taskId}")
                SystemdConnection.call(Methods.SystemdTaskRemove, TaskParams(task.taskId))
            }
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not close the engineering mode through recents", failure)
        }
    }

    private fun tickSafely() {
        val app = context ?: return
        val started = run ?: return
        if (mutableState.value.session !is ActivationSession.Driving) return
        try {
            publish(started.automator.tick().step)
        } catch (failure: Exception) {
            fail(app.getString(R.string.activation_ui_error, failure.describe()))
        }
    }

    /** A step the automator reached while driving; DONE and FAILED end the driving elsewhere. */
    private fun publish(step: ActivationStep) {
        if (step == ActivationStep.FAILED || step == ActivationStep.DONE) return
        val next = ActivationSession.Driving(step)
        if (mutableState.value.session != next) Log.i(TAG, "Activation step $step")
        mutableState.value = mutableState.value.copy(session = next)
    }

    private fun fail(message: String) {
        Log.w(TAG, "Activation failed: $message")
        end(ActivationSession.Failed(message))
    }

    /** The single place an activation ends: the run and its overlay go, [session] is published. */
    private fun end(session: ActivationSession) {
        run?.pump?.cancel()
        run = null
        hideOverlay()
        mutableState.value = mutableState.value.copy(session = session)
    }

    /**
     * Launches the engineering-mode activity only after the white overlay has drawn its first
     * frame, so its UI never flashes before the cover is on screen: a runnable posted to the
     * freshly added overlay view runs after that window's first traversal (attach, layout, draw).
     * The open animation is suppressed on the intent so the activity appears instantly beneath it.
     */
    private fun launchEngineerMode(app: Context, intent: Intent) {
        val launch = Runnable {
            try {
                app.startActivity(intent)
            } catch (failure: RuntimeException) {
                fail(app.getString(R.string.activation_ui_error, failure.describe()))
            }
        }
        val view = overlayView
        if (view != null) view.post(launch) else launch.run()
    }

    /** Adds the plain-white, touch-blocking overlay through the accessibility service's window. */
    private fun showOverlay() {
        val current = service ?: return
        if (overlayView != null) return
        val wm = current.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        val view = View(current).apply {
            setBackgroundColor(Color.WHITE)
            isClickable = true
            var taps = 0
            // Manual escape hatch if the automation stalls: ten taps close the overlay.
            setOnClickListener {
                taps += 1
                if (taps >= DISMISS_TAPS) hideOverlay()
            }
        }
        try {
            wm.addView(view, params)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not show the activation overlay", failure)
            return
        }
        windowManager = wm
        overlayView = view
        overlayParams = params
    }

    private fun hideOverlay() {
        mainHandler.removeCallbacks(blockTouchesAgain)
        val view = overlayView ?: return
        val wm = windowManager
        overlayView = null
        overlayParams = null
        windowManager = null
        try {
            wm?.removeView(view)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not remove the activation overlay", failure)
        }
    }

    /** Toggles `FLAG_NOT_TOUCHABLE` so an injected tap can reach the engineering-mode UI. */
    private fun setOverlayPassThrough(passThrough: Boolean) {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val wm = windowManager ?: return
        val flags = if (passThrough) {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (flags == params.flags) return
        params.flags = flags
        try {
            wm.updateViewLayout(view, params)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not update the activation overlay", failure)
        }
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val component = ComponentName(context, EngineerModeActivationService::class.java)
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == component
        }
    }

    private const val TICK_MS = 400L
    private const val DISMISS_TAPS = 10
    // Longer than a tick, so the overlay stays passable across consecutive injected taps and only
    // blocks touches again once the automator has moved past the tapping phase.
    private const val OVERLAY_PASSTHROUGH_MS = 700L
    private const val TAG = "EngineerModeActivation"
}

@StringRes
internal fun ActivationStep.messageRes(): Int = when (this) {
    ActivationStep.OPENING_ENGINEER_MODE, ActivationStep.IDLE -> R.string.activation_opening
    ActivationStep.DEBUG_LOG -> R.string.activation_open_adb_shell
    ActivationStep.ADB_SHELL -> R.string.activation_enter_command
    ActivationStep.COMMAND -> R.string.activation_press_start
    ActivationStep.DONE -> R.string.activation_done
    ActivationStep.FAILED -> R.string.activation_ui_error
}

class EngineerModeActivationService : AccessibilityService() {
    override fun onServiceConnected() {
        EngineerModeActivation.attach(this)
        Toast.makeText(this, R.string.activation_service_connected, Toast.LENGTH_SHORT).show()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        EngineerModeActivation.onAccessibilityEvent(event)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        EngineerModeActivation.detach(this)
        super.onDestroy()
    }
}
