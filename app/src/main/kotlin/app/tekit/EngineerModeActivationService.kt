package app.tekit

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import app.tekit.activation.AccessibilityNode
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.Step
import app.tekit.activation.UiNode
import app.tekit.activation.WindowSource
import app.tekit.companion.activation.ActivationAttempts
import app.tekit.companion.activation.ActivationController
import app.tekit.companion.activation.engineerModeIntent
import app.tekit.companion.activation.engineeringModeInForeground
import app.tekit.ipc.DaemonCommand
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe

/**
 * The App's half of the engineering-mode activation.
 *
 * It covers the screen with a white accessibility overlay, starts the vendor activity, and drives
 * [EngineerModeAutomator] against the active window every [POLL_MS]. The daemon connects by calling
 * the App's bridge provider, not the other way around, so a daemon attach while the automation runs
 * is the success signal. Ten taps on the overlay and [onInterrupt] are the manual escape paths.
 *
 * Only the Companion role starts the automation; the service ignores a connection under any other
 * role. On connect and on the user-present broadcast it asks [ActivationController] to evaluate the
 * automatic activation.
 */
class EngineerModeActivationService : AccessibilityService(), WindowSource {
    private val main = Handler(Looper.getMainLooper())

    private var userPresentRegistered = false
    private var overlay: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var automator: EngineerModeAutomator? = null
    private var running = false
    private var finishing = false
    private var deadline = 0L
    private var exitDeadline = 0L
    private var tapCount = 0
    private var tapGeneration = 0

    private val openEngineeringMode = Runnable { startEngineeringMode() }
    private val poll = Runnable { tick() }
    private val finishOnDone = Runnable { finishActivation(MSG_DONE) }
    private val waitForExit = Runnable { awaitEngineeringModeExit() }
    private val daemonChanged = DaemonRegistry.Listener { daemon ->
        if (daemon != null) {
            main.post {
                if (running) {
                    finishActivation(MSG_CONNECTED)
                }
            }
        }
    }

    private val userPresent = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (instance === this@EngineerModeActivationService && intent.action == Intent.ACTION_USER_PRESENT) {
                ActivationController.onUserPresent()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if ((application as TekitApplication).companionRuntime == null) return
        val initialized = initializeConnection {
            if (!userPresentRegistered) {
                // SystemUI sends this protected broadcast.
                ContextCompat.registerReceiver(
                    this,
                    userPresent,
                    IntentFilter(Intent.ACTION_USER_PRESENT),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                userPresentRegistered = true
            }
            val info = serviceInfo
            if (info != null && info.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS == 0) {
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                serviceInfo = info
            }
        }
        if (initialized) ActivationController.autoActivate()
    }

    private fun initializeConnection(initialize: () -> Unit): Boolean {
        try {
            initialize()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not initialize the accessibility service", failure)
            disconnect()
            return false
        }
        instance = this
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        if (running) {
            finishActivation("激活被系统中断")
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        if (instance === this) {
            instance = null
        }
        val wasRunning = running
        running = false
        finishing = false
        automator = null
        tapGeneration++
        DaemonRegistry.removeListener(daemonChanged)
        main.removeCallbacksAndMessages(null)

        if (userPresentRegistered) {
            userPresentRegistered = false
            try {
                unregisterReceiver(userPresent)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not unregister the user-present receiver", failure)
            }
        }
        removeOverlay()
        if (wasRunning) {
            ActivationController.finished("无障碍服务已断开")
        }
    }

    /** Starts one activation; called from [ActivationController] on the main thread. */
    internal fun startActivation() {
        if (running || finishing || DaemonRegistry.isConnected()) {
            return
        }
        if (!UnlockState.isScreenUnlocked(this)) {
            ActivationController.finished(MSG_LOCKED)
            return
        }
        val target = ManagedProfilePointer.read(this)
        if (target == null) {
            ActivationController.finished(getString(R.string.activation_target_missing))
            return
        }
        if (!ActivationAttempts.mark(this)) {
            ActivationController.finished("无法保存激活记录")
            return
        }
        val sourceDir = applicationInfo.sourceDir
        if (sourceDir.isNullOrBlank()) {
            ActivationController.finished("找不到 App APK 路径")
            return
        }
        val command = try {
            DaemonCommand.command(sourceDir, target)
        } catch (failure: RuntimeException) {
            ActivationController.finished("无法构造激活命令：${failure.describe()}")
            return
        }
        running = true
        finishing = false
        tapCount = 0
        deadline = SystemClock.uptimeMillis() + ACTIVATION_TIMEOUT_MS
        ActivationController.started()
        automator = EngineerModeAutomator(this@EngineerModeActivationService, command)
        DaemonRegistry.addListener(daemonChanged)
        if (!showOverlay()) {
            finishActivation("无法显示激活遮罩")
        }
    }

    override fun window(): UiNode? = rootInActiveWindow?.let(::AccessibilityNode)

    override fun pressHome(): Boolean =
        try {
            performGlobalAction(GLOBAL_ACTION_HOME)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not press Home: ${failure.describe()}", failure)
            false
        }

    /**
     * Injects a tap at [x], [y]. The white overlay is touchable so it can catch the ten-tap escape;
     * injected touch must therefore pass through it for the moment of the gesture.
     */
    override fun tap(x: Int, y: Int): Boolean {
        if (!running || overlay == null) {
            return false
        }
        setOverlayTouchable(false)
        val generation = ++tapGeneration
        main.postDelayed({
            if (!running || generation != tapGeneration) {
                restoreOverlayTouch(generation)
                return@postDelayed
            }
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS),
                )
                .build()
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    restoreOverlayTouch(generation)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    restoreOverlayTouch(generation)
                }
            }
            val dispatched = try {
                dispatchGesture(gesture, callback, main)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not inject a tap: ${failure.describe()}", failure)
                false
            }
            if (!dispatched) {
                restoreOverlayTouch(generation)
            } else {
                main.postDelayed({ restoreOverlayTouch(generation) }, TAP_TIMEOUT_MS)
            }
        }, TAP_DELAY_MS)
        return true
    }

    private fun showOverlay(): Boolean {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        val view = View(this).apply {
            setBackgroundColor(Color.WHITE)
            isClickable = true
            setOnClickListener { onOverlayClick() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        return try {
            windowManager.addView(view, params)
            overlay = view
            overlayParams = params
            view.post(openEngineeringMode)
            true
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not add the activation overlay: ${failure.describe()}", failure)
            false
        }
    }

    private fun startEngineeringMode() {
        if (!running) {
            return
        }
        val intent = engineerModeIntent().addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        try {
            startActivity(intent)
        } catch (failure: ActivityNotFoundException) {
            finishActivation("设备上没有工程模式")
            return
        } catch (failure: RuntimeException) {
            finishActivation("无法打开工程模式：${failure.describe()}")
            return
        }
        main.postDelayed(poll, POLL_MS)
    }

    private fun tick() {
        if (!running) {
            return
        }
        if (SystemClock.uptimeMillis() >= deadline) {
            finishActivation("激活超时（${ACTIVATION_TIMEOUT_MS / 1000} 秒）")
            return
        }
        val script = automator
        if (script == null) {
            finishActivation("激活状态丢失")
            return
        }
        val step = try {
            script.tick()
        } catch (failure: RuntimeException) {
            finishActivation("工程模式自动化失败：${failure.describe()}")
            return
        }
        when (step) {
            Step.DONE -> {
                main.removeCallbacks(poll)
                main.postDelayed(finishOnDone, DONE_DELAY_MS)
            }
            Step.FAILED -> finishActivation("工程模式自动化失败：${script.failure ?: "未知原因"}")
            else -> main.postDelayed(poll, POLL_MS)
        }
    }

    private fun onOverlayClick() {
        tapCount += 1
        if (tapCount >= ESCAPE_TAPS) {
            finishActivation("已手动退出激活", waitForExit = false)
        }
    }

    /**
     * Stops the automation and reports [message]. The overlay is removed only after the vendor page
     * has left the foreground, so Home has time to take effect; [waitForExit] false is the manual
     * escape, where the user asked to get out at once.
     */
    private fun finishActivation(message: String, waitForExit: Boolean = true) {
        if (!running && overlay == null) {
            return
        }
        if (finishing && waitForExit) return
        finishing = true
        running = false
        main.removeCallbacks(poll)
        main.removeCallbacks(finishOnDone)
        main.removeCallbacks(this.waitForExit)
        DaemonRegistry.removeListener(daemonChanged)
        val script = automator
        automator = null
        // Leave the vendor page only when it is still in front; a failed automation may already
        // have returned the user to the app, and pressing Home then would be an unrelated jump.
        if (engineeringPageInForeground() && (script == null || script.step != Step.DONE)) {
            pressHome()
        }
        ActivationController.finished(message)
        if (!waitForExit || overlay == null) {
            removeOverlay()
            finishing = false
            return
        }
        exitDeadline = SystemClock.uptimeMillis() + OVERLAY_EXIT_TIMEOUT_MS
        main.postDelayed(this.waitForExit, EXIT_POLL_MS)
    }

    /**
     * Removes the overlay once [Endpoints.ENGINEER_MODE_PACKAGE] is no longer the active window.
     * A page that does not leave within [OVERLAY_EXIT_TIMEOUT_MS] gets one more Home press and the
     * overlay is removed anyway; the ten-tap escape remains available throughout.
     */
    private fun awaitEngineeringModeExit() {
        if (overlay == null) {
            finishing = false
            return
        }
        if (engineeringPageInForeground()) {
            if (SystemClock.uptimeMillis() >= exitDeadline) {
                Log.w(TAG, "the engineering-mode page is still in front; hiding the overlay")
                pressHome()
                removeOverlay()
                finishing = false
                return
            }
            main.postDelayed(waitForExit, EXIT_POLL_MS)
            return
        }
        removeOverlay()
        finishing = false
    }

    private fun engineeringPageInForeground(): Boolean = try {
        engineeringModeInForeground(rootInActiveWindow?.packageName?.toString())
    } catch (failure: RuntimeException) {
        Log.w(TAG, "could not read the active window: ${failure.describe()}", failure)
        false
    }

    private fun restoreOverlayTouch(generation: Int) {
        if (generation == tapGeneration) {
            setOverlayTouchable(true)
        }
    }

    private fun setOverlayTouchable(touchable: Boolean) {
        val view = overlay ?: return
        val params = overlayParams ?: return
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (flags == params.flags) {
            return
        }
        params.flags = flags
        try {
            windowManager.updateViewLayout(view, params)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not update the activation overlay: ${failure.describe()}", failure)
        }
    }

    private fun removeOverlay() {
        val view = overlay ?: return
        overlay = null
        overlayParams = null
        view.removeCallbacks(openEngineeringMode)
        try {
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            windowManager.removeView(view)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not remove the activation overlay: ${failure.describe()}", failure)
        }
    }

    companion object {
        @Volatile
        private var instance: EngineerModeActivationService? = null

        fun isConnected(): Boolean = instance != null

        fun current(): EngineerModeActivationService? = instance

        private const val TAG = "EngineerActivation"
        private const val POLL_MS = 400L
        private const val ACTIVATION_TIMEOUT_MS = 60_000L
        private const val DONE_DELAY_MS = 1_500L
        private const val EXIT_POLL_MS = 250L
        private const val OVERLAY_EXIT_TIMEOUT_MS = 5_000L
        private const val ESCAPE_TAPS = 10
        private const val TAP_DURATION_MS = 50L
        private const val TAP_DELAY_MS = 50L
        private const val TAP_TIMEOUT_MS = 500L
        private const val MSG_DONE = "工程模式命令已执行，等待 daemon 连接"
        private const val MSG_CONNECTED = "daemon 已连接"
        private const val MSG_LOCKED = "解锁后才能激活"
    }
}
