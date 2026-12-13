package app.tekit

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Entry point for starting teksystemd from the UI.
 *
 * With a daemon already attached this is a no-op. Without the accessibility service the only useful
 * action is sending the user to the system settings, because activation is an accessibility script.
 * Otherwise the service runs the engineering-mode script; its progress and result are exposed here
 * so the status screen does not need a second state owner.
 */
object ActivationController {
    fun interface Listener {
        fun onActivationChanged()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    private var lastMessage: String? = null

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onActivationChanged()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun message(): String? = lastMessage

    fun isAccessibilityConnected(): Boolean = EngineerModeActivationService.isConnected()

    fun activate(activity: Activity) {
        if (DaemonRegistry.isConnected()) {
            return
        }
        val service = EngineerModeActivationService.current()
        if (service == null) {
            setMessage("请先启用 tekit 无障碍服务")
            Toast.makeText(activity, "请先启用 tekit 无障碍服务", Toast.LENGTH_LONG).show()
            try {
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (failure: ActivityNotFoundException) {
                Log.w(TAG, "the accessibility settings screen is unavailable", failure)
                Toast.makeText(activity, "无法打开无障碍设置", Toast.LENGTH_LONG).show()
            }
            return
        }
        service.startActivation()
    }

    internal fun started() {
        setMessage("正在激活 daemon…")
    }

    internal fun finished(message: String) {
        setMessage(message)
    }

    private fun setMessage(value: String) {
        lastMessage = value
        listeners.forEach { listener ->
            try {
                listener.onActivationChanged()
            } catch (failure: RuntimeException) {
                Log.w(TAG, "an activation listener failed", failure)
            }
        }
    }

    private const val TAG = "ActivationController"
}
