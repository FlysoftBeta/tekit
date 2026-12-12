package app.tekit

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import java.util.concurrent.CopyOnWriteArraySet

/** Coordinates the accessibility service and the one activity that starts it. */
object ActivationController {
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var state: String = "未激活"
        private set

    @Volatile
    private var running = false

    @Volatile
    private var pending = false

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun activate(activity: Activity) {
        pending = true
        val service = EngineerModeActivationService.current
        if (service == null) {
            state = "无障碍服务未连接，请在系统设置中开启"
            notifyListeners()
            Toast.makeText(activity, state, Toast.LENGTH_LONG).show()
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        start(service)
    }

    fun onServiceConnected() {
        if (!pending) return
        val service = EngineerModeActivationService.current ?: return
        if (DaemonRegistry.service() != null) {
            pending = false
            return
        }
        start(service)
    }

    private fun start(service: EngineerModeActivationService) {
        if (DaemonRegistry.service() != null) {
            pending = false
            state = "daemon 已连接"
            notifyListeners()
            return
        }
        pending = false
        running = true
        state = "正在打开工程模式"
        notifyListeners()
        service.startActivation(service.applicationInfo.sourceDir)
    }

    fun onActivationProgress(message: String) {
        state = message
        notifyListeners()
    }

    fun onActivationFinished(message: String) {
        running = false
        state = message
        notifyListeners()
    }

    fun onDaemonAttached() {
        if (running) {
            EngineerModeActivationService.current?.onDaemonAttached()
            running = false
        }
        state = "daemon 已连接"
        notifyListeners()
    }

    private fun notifyListeners() {
        listeners.forEach { it() }
    }
}
