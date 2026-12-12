package app.tekit

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import java.lang.ref.WeakReference
import app.tekit.activation.AccessibilityNode
import app.tekit.activation.EngineerModeScript
import app.tekit.activation.UiNode
import app.tekit.activation.WindowSource

/**
 * Drives the vendor engineering-mode UI with the App's own accessibility service, then starts the
 * daemon from the App's installed APK. The command is typed into the OEM Adb shell field; the
 * daemon itself is uid 1000 and never needs adb or a separate executable.
 */
class EngineerModeActivationService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var script: EngineerModeScript? = null
    private var running = false

    override fun onServiceConnected() {
        currentRef = WeakReference(this)
        Log.i(TAG, "accessibility service connected")
        ActivationController.onServiceConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        finish("激活被中断")
    }

    override fun onDestroy() {
        if (currentRef?.get() === this) currentRef = null
        finish("无障碍服务已关闭")
        super.onDestroy()
    }

    fun startActivation(apkPath: String) {
        if (running) return
        running = true
        script = EngineerModeScript(windowSource(), daemonCommand(apkPath))
        addOverlay()
        ActivationController.onActivationProgress("正在打开工程模式")
        handler.postDelayed(Runnable { tick() }, TICK_MS)
        handler.postDelayed({ finish("激活超时") }, TIMEOUT_MS)
        val view = overlay
        if (view != null) view.post { startEngineerMode() } else startEngineerMode()
    }

    fun onDaemonAttached() {
        if (running) {
            finish("daemon 已连接")
        }
    }

    private fun tick() {
        if (!running) return
        val currentScript = script ?: return
        currentScript.tick()
        when (currentScript.step) {
            EngineerModeScript.Step.DONE -> {
                ActivationController.onActivationProgress("命令已提交，等待 daemon")
                handler.postDelayed({ finish("daemon 启动中") }, 1_500)
            }
            EngineerModeScript.Step.FAILED -> finish("工程模式自动化失败")
            else -> handler.postDelayed(Runnable { tick() }, TICK_MS)
        }
    }

    private fun startEngineerMode() {
        val components = listOf(
            ComponentName(ENGINEER_PACKAGE, "$ENGINEER_PACKAGE.ActivityB"),
            ComponentName(ENGINEER_PACKAGE, "$ENGINEER_PACKAGE.EngineerModeActivity"),
        )
        for (component in components) {
            val intent = Intent().setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            try {
                startActivity(intent)
                return
            } catch (failure: ActivityNotFoundException) {
                Log.w(TAG, "missing $component", failure)
            } catch (failure: SecurityException) {
                Log.w(TAG, "cannot start $component", failure)
            }
        }
        finish("找不到工程模式 Activity")
    }

    private fun addOverlay() {
        if (overlay != null) return
        val manager = getSystemService(WindowManager::class.java) ?: return
        val view = View(this).apply {
            setBackgroundColor(Color.WHITE)
            isClickable = true
            var clicks = 0
            setOnClickListener {
                if (++clicks >= 10) finish("已手动关闭遮罩")
            }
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
        runCatching { manager.addView(view, params) }
            .onFailure { Log.e(TAG, "could not add the activation overlay", it) }
        overlay = view
    }

    private fun removeOverlay() {
        val view = overlay ?: return
        overlay = null
        runCatching {
            getSystemService(WindowManager::class.java)?.removeView(view)
        }.onFailure { Log.w(TAG, "could not remove the activation overlay", it) }
    }

    private fun finish(message: String) {
        if (!running) {
            removeOverlay()
            return
        }
        running = false
        handler.removeCallbacksAndMessages(null)
        removeOverlay()
        script = null
        ActivationController.onActivationFinished(message)
        Log.i(TAG, "activation finished: $message")
    }

    private fun windowSource(): WindowSource = object : WindowSource {
        override fun window(): UiNode? = rootInActiveWindow?.let(::AccessibilityNode)

        override fun pressHome(): Boolean =
            performGlobalAction(GLOBAL_ACTION_HOME)
    }

    private fun daemonCommand(apkPath: String): String {
        val quoted = "'" + apkPath.replace("'", "'\\''") + "'"
        return "CLASSPATH=$quoted /system/bin/app_process /system/bin --nice-name=daemon " +
            "app.tekit.daemon.DaemonMain"
    }

    companion object {
        private const val TAG = "tekit-app-activation"
        private const val ENGINEER_PACKAGE = "com.sprd.engineermode"
        private const val TICK_MS = 400L
        private const val TIMEOUT_MS = 60_000L

        @Volatile
        private var currentRef: WeakReference<EngineerModeActivationService>? = null

        val current: EngineerModeActivationService?
            get() = currentRef?.get()
    }
}
