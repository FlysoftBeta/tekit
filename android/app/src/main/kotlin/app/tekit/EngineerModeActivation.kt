package app.tekit

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ActivationStep {
    IDLE,
    OPENING_ENGINEER_MODE,
    DEBUG_LOG,
    ADB_SHELL,
    SCRIPT_PATH,
    START,
    WAITING_ENG,
    DONE,
    FAILED,
}

internal data class ActivationState(
    val step: ActivationStep = ActivationStep.IDLE,
    val accessibilityEnabled: Boolean = false,
    val message: String? = null,
)

/**
 * Drives the SPRD engineering-mode UI with an AccessibilityService. The App cannot start eng
 * directly; the engineering mode exposes a shell that runs a command as the privileged user, and
 * the only supported entry point is its UI.
 */
internal object EngineerModeActivation {
    private const val ENGINEER_PACKAGE = "com.sprd.engineermode"
    private const val ENGINEER_ACTIVITY = "$ENGINEER_PACKAGE.EngineerModeActivity"
    private const val TIMEOUT_MS = 30_000L

    private val mutableState = MutableStateFlow(ActivationState())
    val state: StateFlow<ActivationState> = mutableState.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var service: AccessibilityService? = null
    private var pump: Job? = null
    private var deadline = 0L
    private var step = ActivationStep.IDLE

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
        if (!isAccessibilityEnabled(app)) {
            fail(app.getString(R.string.activation_need_accessibility))
            return
        }
        if (step in runningSteps) return
        val intent = Intent().setComponent(ComponentName(ENGINEER_PACKAGE, ENGINEER_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (app.packageManager.resolveActivity(intent, 0) == null) {
            fail(app.getString(R.string.activation_no_engineer_mode))
            return
        }
        step = ActivationStep.OPENING_ENGINEER_MODE
        mutableState.value = ActivationState(step, true, app.getString(R.string.activation_opening))
        deadline = System.currentTimeMillis() + TIMEOUT_MS
        app.startActivity(intent)
        pump?.cancel()
        pump = CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            while (System.currentTimeMillis() < deadline) {
                tickSafely()
                if (step == ActivationStep.DONE || step == ActivationStep.FAILED || step == ActivationStep.START) break
                delay(400)
            }
            when (step) {
                ActivationStep.START -> awaitEng(app)
                ActivationStep.DONE, ActivationStep.FAILED, ActivationStep.WAITING_ENG -> Unit
                else -> fail(app.getString(R.string.activation_timeout, stepName(app)))
            }
        }
    }

    fun cancel() {
        pump?.cancel()
        pump = null
        step = ActivationStep.IDLE
        mutableState.value = mutableState.value.copy(step = ActivationStep.IDLE, message = null)
    }

    internal fun attach(service: AccessibilityService) {
        this.service = service
        refreshEnabled(service)
        if (step == ActivationStep.OPENING_ENGINEER_MODE) tickSafely()
    }

    internal fun detach(service: AccessibilityService) {
        if (this.service === service) this.service = null
        refreshEnabled(service)
    }

    internal fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (step in setOf(
                ActivationStep.OPENING_ENGINEER_MODE,
                ActivationStep.DEBUG_LOG,
                ActivationStep.ADB_SHELL,
                ActivationStep.SCRIPT_PATH,
                ActivationStep.START,
            )
        ) {
            tickSafely()
        }
    }

    private fun tickSafely() {
        try {
            tick()
        } catch (failure: Exception) {
            val context = context ?: return
            fail(context.getString(R.string.activation_ui_error, failure.message ?: failure.javaClass.simpleName))
        }
    }

    private suspend fun awaitEng(context: Context) {
        if (step == ActivationStep.FAILED) return
        step = ActivationStep.WAITING_ENG
        mutableState.value = mutableState.value.copy(step = step, message = context.getString(R.string.activation_waiting_eng))
        val connected = withTimeoutOrNull(TIMEOUT_MS) {
            SystemdConnection.state.first { it.connection is Connection.Connected }
            true
        } == true
        if (connected) {
            step = ActivationStep.DONE
            mutableState.value = mutableState.value.copy(step = step, message = context.getString(R.string.activation_done))
        } else {
            fail(context.getString(R.string.activation_eng_timeout))
        }
    }

    private fun tick() {
        val service = service ?: return
        val app = context ?: return
        val root = service.rootInActiveWindow ?: return
        when (step) {
            ActivationStep.OPENING_ENGINEER_MODE -> {
                if (clickText(root, "DEBUG&LOG", "DEBUG & LOG", "DEBUG")) moveTo(ActivationStep.DEBUG_LOG, app)
            }
            ActivationStep.DEBUG_LOG -> {
                if (clickText(root, "Adb Shell", "ADB Shell", "adb shell")) moveTo(ActivationStep.ADB_SHELL, app)
            }
            ActivationStep.ADB_SHELL -> {
                val field = findEditable(root)
                if (field != null && setText(field, Endpoints.SYSTEMD_SCRIPT)) {
                    moveTo(ActivationStep.SCRIPT_PATH, app)
                }
            }
            ActivationStep.SCRIPT_PATH -> {
                if (clickText(root, "START", "Start")) {
                    moveTo(ActivationStep.START, app)
                    // eng keeps starting in the background; closing the vendor UI avoids leaving it
                    // on top of the App while activation waits for the Binder attach.
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }
            }
            else -> Unit
        }
    }

    private fun moveTo(next: ActivationStep, context: Context) {
        step = next
        mutableState.value = mutableState.value.copy(step = next, message = context.getString(stepText(next)))
    }

    private fun stepText(step: ActivationStep): Int = when (step) {
        ActivationStep.DEBUG_LOG -> R.string.activation_open_debug_log
        ActivationStep.ADB_SHELL -> R.string.activation_open_adb_shell
        ActivationStep.SCRIPT_PATH -> R.string.activation_enter_script
        ActivationStep.START -> R.string.activation_press_start
        else -> R.string.activation_opening
    }

    private fun stepName(context: Context): String = context.getString(
        when (step) {
            ActivationStep.OPENING_ENGINEER_MODE -> R.string.activation_opening
            ActivationStep.DEBUG_LOG -> R.string.activation_open_debug_log
            ActivationStep.ADB_SHELL -> R.string.activation_open_adb_shell
            ActivationStep.SCRIPT_PATH -> R.string.activation_enter_script
            ActivationStep.START -> R.string.activation_press_start
            ActivationStep.WAITING_ENG -> R.string.activation_waiting_eng
            else -> R.string.activation_opening
        },
    )

    private fun fail(message: String) {
        step = ActivationStep.FAILED
        mutableState.value = mutableState.value.copy(step = ActivationStep.FAILED, message = message)
        pump?.cancel()
        pump = null
    }

    private fun clickText(root: AccessibilityNodeInfo, vararg needles: String): Boolean {
        for (needle in needles) {
            val nodes = root.findAccessibilityNodeInfosByText(needle).orEmpty()
            for (node in nodes) {
                val text = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                val matches = text.contains(needle, ignoreCase = true) || description.contains(needle, ignoreCase = true)
                if (!matches) continue
                val target = clickableAncestor(node) ?: node
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return false
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (root.className?.toString()?.contains("EditText") == true && root.isEditable) return root
        for (index in 0 until root.childCount) {
            val child = root.getChild(index) ?: continue
            findEditable(child)?.let { return it }
        }
        return null
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) return true
        // Some vendor EditTexts refuse ACTION_SET_TEXT but accept a paste.
        val appContext = this.context ?: return false
        val clipboard = appContext.getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("tekit script", value))
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return null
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

    private val runningSteps = setOf(
        ActivationStep.OPENING_ENGINEER_MODE,
        ActivationStep.DEBUG_LOG,
        ActivationStep.ADB_SHELL,
        ActivationStep.SCRIPT_PATH,
        ActivationStep.START,
        ActivationStep.WAITING_ENG,
    )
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
