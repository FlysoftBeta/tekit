package app.tekit

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

/**
 * Entry point for starting tekit-daemon from the UI.
 *
 * An activation first probes the daemon's instance lock: a running daemon is asked to attach, and
 * only when no daemon holds the lock does the accessibility service drive the engineering-mode
 * script. The automatic path ([autoActivate]) never opens the accessibility settings; only the
 * interactive path does, because activation is an accessibility script.
 *
 * Progress and the result are exposed here so the status screen does not need a second state
 * owner.
 */
object ActivationController {
    fun interface Listener {
        fun onActivationChanged()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val inProgressLock = Any()

    @Volatile
    private var lastMessage: String? = null

    @Volatile
    private var inProgress = false

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onActivationChanged()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun message(): String? = lastMessage

    fun isAccessibilityConnected(): Boolean = EngineerModeActivationService.isConnected()

    /** Whether one activation run is in progress; the status screen disables its button while so. */
    fun isRunning(): Boolean = inProgress

    /**
     * Starts activation for a user action. With [interactive] false a missing accessibility service
     * only produces a message instead of opening the system settings.
     */
    fun activate(activity: Activity, interactive: Boolean = true) {
        if (DaemonRegistry.isConnected()) {
            return
        }
        if (!begin()) {
            return
        }
        thread(isDaemon = true, name = "tekit-activation") {
            try {
                runActivation(activity, interactive)
            } finally {
                inProgress = false
                notifyListeners()
            }
        }
    }

    /** The automatic path: probes the daemon and never opens the accessibility settings. */
    fun autoActivate(activity: Activity) {
        activate(activity, interactive = false)
    }

    internal fun started() {
        setMessage("正在激活 daemon…")
    }

    internal fun finished(message: String) {
        setMessage(message)
    }

    private fun runActivation(activity: Activity, interactive: Boolean) {
        if (DaemonProbe.probeAndRequestAttach()) {
            if (awaitAttach()) {
                setMessage(MSG_DAEMON_CONNECTED)
            } else {
                setMessage(MSG_DAEMON_RUNNING)
            }
            return
        }
        activity.runOnUiThread { activateWithoutDaemon(activity, interactive) }
    }

    /**
     * Handles the "no daemon holds the lock" branch on the main thread. The service is read here so
     * a service that disconnects while the probe runs is not driven after its death.
     */
    private fun activateWithoutDaemon(activity: Activity, interactive: Boolean) {
        val service = EngineerModeActivationService.current()
        if (service == null) {
            setMessage(MSG_NO_ACCESSIBILITY)
            if (interactive && !activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, MSG_NO_ACCESSIBILITY, Toast.LENGTH_LONG).show()
                openAccessibilitySettings(activity)
            }
            return
        }
        if (DaemonRegistry.isConnected()) {
            setMessage(MSG_DAEMON_CONNECTED)
            return
        }
        service.startActivation()
    }

    private fun openAccessibilitySettings(activity: Activity) {
        try {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (failure: ActivityNotFoundException) {
            Log.w(TAG, "the accessibility settings screen is unavailable", failure)
            Toast.makeText(activity, "无法打开无障碍设置", Toast.LENGTH_LONG).show()
        }
    }

    /** The daemon answers an attach request through [DaemonRegistry], not on the lock socket. */
    private fun awaitAttach(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ATTACH_TIMEOUT_MS
        while (true) {
            if (DaemonRegistry.isConnected()) {
                return true
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) {
                return false
            }
            try {
                Thread.sleep(minOf(ATTACH_POLL_MS, remaining))
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                return DaemonRegistry.isConnected()
            }
        }
    }

    private fun begin(): Boolean {
        synchronized(inProgressLock) {
            if (inProgress) {
                return false
            }
            inProgress = true
        }
        return true
    }

    private fun setMessage(value: String) {
        lastMessage = value
        notifyListeners()
    }

    private fun notifyListeners() {
        listeners.forEach { listener ->
            try {
                listener.onActivationChanged()
            } catch (failure: RuntimeException) {
                Log.w(TAG, "an activation listener failed", failure)
            }
        }
    }

    private const val TAG = "ActivationController"
    private const val ATTACH_TIMEOUT_MS = 5_000L
    private const val ATTACH_POLL_MS = 100L
    private const val MSG_DAEMON_CONNECTED = "daemon 已连接"
    private const val MSG_DAEMON_RUNNING = "daemon 在运行但未连接"
    private const val MSG_NO_ACCESSIBILITY = "请先启用 tekit 无障碍服务"
}
