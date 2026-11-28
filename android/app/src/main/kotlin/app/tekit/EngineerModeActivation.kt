package app.tekit

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import app.tekit.activation.AccessibilityUiNode
import app.tekit.activation.ActivationStep
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.RootSource
import app.tekit.activation.UiNode
import app.tekit.protocol.Endpoints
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

internal data class ActivationState(
    val step: ActivationStep = ActivationStep.IDLE,
    val accessibilityEnabled: Boolean = false,
    val waitingForDaemon: Boolean = false,
    val message: String? = null,
)

/**
 * Drives the SPRD engineering-mode UI with an AccessibilityService. The App cannot start the
 * daemon directly; the engineering mode exposes a shell that runs a command as the privileged
 * user, and the only supported entry point is its UI. The UI steps are shared with tekadbd through
 * [EngineerModeAutomator]; this object only supplies the AccessibilityService node source.
 */
internal object EngineerModeActivation {
    private const val ENGINEER_PACKAGE = "com.sprd.engineermode"
    private const val ENGINEER_ACTIVITY = "$ENGINEER_PACKAGE.EngineerModeActivity"
    private const val TIMEOUT_MS = 30_000L
    private const val TAP_DURATION_MS = 50L

    private val mutableState = MutableStateFlow(ActivationState())
    val state: StateFlow<ActivationState> = mutableState.asStateFlow()

    private var context: Context? = null
    private var service: AccessibilityService? = null
    private var pump: Job? = null
    private var automation: EngineerModeAutomator? = null
    private var deadline = 0L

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
            return current.dispatchGesture(gesture, null, null)
        }
    }

    fun refreshEnabled(context: Context) {
        this.context = context.applicationContext
        val enabled = isAccessibilityEnabled(context)
        mutableState.value = mutableState.value.copy(accessibilityEnabled = enabled)
    }

    fun openAccessibilitySettings(context: Context) {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
        if (pump?.isActive == true) {
            Log.i(TAG, "Activation is already running")
            return
        }
        val intent = Intent().setComponent(ComponentName(ENGINEER_PACKAGE, ENGINEER_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (app.packageManager.resolveActivity(intent, 0) == null) {
            fail(app.getString(R.string.activation_no_engineer_mode))
            return
        }
        val started = EngineerModeAutomator(rootSource, Endpoints.ENGINEER_DAEMON_COMMAND)
        automation = started
        started.start()
        deadline = System.currentTimeMillis() + TIMEOUT_MS
        publish(app, ActivationStep.OPENING_ENGINEER_MODE)
        Log.i(TAG, "Opening the engineering mode")
        try {
            app.startActivity(intent)
        } catch (failure: RuntimeException) {
            fail(app.getString(R.string.activation_ui_error, failure.message ?: failure.javaClass.simpleName))
            return
        }
        pump?.cancel()
        pump = CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            awaitAutomation(app, started)
        }
    }

    fun cancel() {
        pump?.cancel()
        pump = null
        automation = null
        mutableState.value = mutableState.value.copy(
            step = ActivationStep.IDLE,
            waitingForDaemon = false,
            message = null,
        )
    }

    internal fun attach(service: AccessibilityService) {
        this.service = service
        refreshEnabled(service)
        Log.i(TAG, "Accessibility service connected, accessibilityEnabled=${isAccessibilityEnabled(service)}")
        if (automation != null) tickSafely()
    }

    internal fun detach(service: AccessibilityService) {
        if (this.service === service) this.service = null
        refreshEnabled(service)
    }

    internal fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (mutableState.value.waitingForDaemon) return
        val step = automation?.currentStep ?: return
        if (step != ActivationStep.OPENING_ENGINEER_MODE &&
            step != ActivationStep.DEBUG_LOG &&
            step != ActivationStep.ADB_SHELL &&
            step != ActivationStep.COMMAND
        ) {
            return
        }
        tickSafely()
    }

    private suspend fun awaitAutomation(app: Context, started: EngineerModeAutomator) {
        while (started.currentStep != ActivationStep.DONE) {
            if (System.currentTimeMillis() > deadline) {
                fail(app.getString(R.string.activation_timeout, stepName(app, started.currentStep)))
                return
            }
            tickSafely()
            delay(TICK_MS)
        }
        awaitDaemon(app)
    }

    private suspend fun awaitDaemon(app: Context) {
        mutableState.value = mutableState.value.copy(
            step = ActivationStep.COMMAND,
            waitingForDaemon = true,
            message = app.getString(R.string.activation_waiting_eng),
        )
        val connected = withTimeoutOrNull(TIMEOUT_MS) {
            SystemdConnection.state.first { it.connection is Connection.Connected }
            true
        } == true
        if (mutableState.value.step == ActivationStep.FAILED) return
        if (connected) {
            Log.i(TAG, "The daemon connected after the activation")
            mutableState.value = mutableState.value.copy(
                step = ActivationStep.DONE,
                waitingForDaemon = false,
                message = app.getString(R.string.activation_done),
            )
        } else {
            fail(app.getString(R.string.activation_eng_timeout))
        }
    }

    private fun tickSafely() {
        val app = context ?: return
        val started = automation ?: return
        if (mutableState.value.waitingForDaemon) return
        try {
            val progress = started.tick()
            publish(app, progress.step)
        } catch (failure: Exception) {
            fail(app.getString(R.string.activation_ui_error, failure.message ?: failure.javaClass.simpleName))
        }
    }

    private fun publish(app: Context, step: ActivationStep) {
        if (step == ActivationStep.FAILED) return
        if (mutableState.value.step != step) Log.i(TAG, "Activation step $step")
        mutableState.value = mutableState.value.copy(
            step = step,
            waitingForDaemon = false,
            message = app.getString(stepMessage(step)),
        )
    }

    private fun stepMessage(step: ActivationStep): Int = when (step) {
        ActivationStep.OPENING_ENGINEER_MODE, ActivationStep.IDLE -> R.string.activation_opening
        ActivationStep.DEBUG_LOG -> R.string.activation_open_adb_shell
        ActivationStep.ADB_SHELL -> R.string.activation_enter_command
        ActivationStep.COMMAND -> R.string.activation_press_start
        ActivationStep.DONE -> R.string.activation_done
        ActivationStep.FAILED -> R.string.activation_ui_error
    }

    private fun stepName(app: Context, step: ActivationStep): String = app.getString(stepMessage(step))

    private fun fail(message: String) {
        Log.w(TAG, "Activation failed: $message")
        pump?.cancel()
        pump = null
        automation = null
        mutableState.value = mutableState.value.copy(
            step = ActivationStep.FAILED,
            waitingForDaemon = false,
            message = message,
        )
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
    private const val TAG = "EngineerModeActivation"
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
