package app.tekit

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import app.tekit.protocol.describe
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

/**
 * Entry point for starting tekit-daemon from the UI.
 *
 * An activation first probes the daemon's instance lock: a running daemon is asked to attach, and
 * only when no daemon holds the lock does the accessibility service drive the engineering-mode
 * script. The automatic path ([autoActivate]) never opens the accessibility settings; only the
 * interactive path does, because activation is an accessibility script. The background startup
 * ([autoStart]) probes the same way and waits for the accessibility service to connect instead of
 * opening its settings.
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
    private val autoStartLock = Any()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var lastMessage: String? = null

    @Volatile
    private var inProgress = false

    /** Set while an auto-start waits for the accessibility service or for the lock screen to go. */
    private var autoStartPending = false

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
     *
     * Activation writes `/sdcard/tekit/daemon.sh`, which the direct-boot App cannot do before the
     * first unlock, and drives the screen, which the lock screen covers. While the device is locked
     * an interactive request is refused with a message and an automatic one waits in [autoStart].
     */
    fun activate(activity: Activity, interactive: Boolean = true) {
        if (!UnlockState.isScreenUnlocked(activity)) {
            if (interactive) setMessage(MSG_LOCKED) else autoStart()
            return
        }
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

    /**
     * Starts activation for the background startup, without an Activity.
     *
     * A request made while the accessibility service is not connected or the device is locked is
     * remembered and completed by [onServiceConnected] or [onUserPresent]. The interactive path ([activate]) never uses this request flag, so
     * the two entry points cannot activate twice: [begin] admits one run at a time.
     */
    fun autoStart() {
        synchronized(autoStartLock) {
            if (DaemonRegistry.isConnected() || inProgress) return
            autoStartPending = true
        }
        startAutoIfReady()
    }

    /** The accessibility service connected; completes an auto-start that was waiting for it. */
    fun onServiceConnected() {
        startAutoIfReady()
    }

    /**
     * The lock screen was dismissed; completes an auto-start that was waiting for it. The keyguard
     * state may trail the broadcast, so it is read again shortly after.
     */
    fun onUserPresent() {
        USER_PRESENT_CHECKS_MS.forEach { delayMs -> main.postDelayed(::startAutoIfReady, delayMs) }
    }

    /**
     * Admits one pending auto-start when every prerequisite holds. The service is read under the
     * lock so a service that disconnected while the request waited is not driven.
     */
    private fun startAutoIfReady() {
        val service = synchronized(autoStartLock) {
            if (!autoStartPending) return
            if (DaemonRegistry.isConnected()) {
                // The request is served; a later service reconnect must not activate again.
                autoStartPending = false
                return
            }
            if (inProgress) return
            val connected = EngineerModeActivationService.current() ?: return
            if (!UnlockState.isScreenUnlocked(connected)) return
            if (!begin()) return
            autoStartPending = false
            connected
        }
        thread(isDaemon = true, name = "tekit-auto-activation") {
            try {
                runAutoActivation()
            } catch (failure: RuntimeException) {
                Log.w(TAG, "the automatic activation failed: ${failure.describe()}", failure)
            } finally {
                inProgress = false
                notifyListeners()
            }
        }
    }

    internal fun started() {
        setMessage("正在激活 daemon…")
    }

    internal fun finished(message: String) {
        setMessage(message)
    }

    private fun runActivation(activity: Activity, interactive: Boolean) {
        if (awaitAttach(DAEMON_BOOT_ATTACH_TIMEOUT_MS)) {
            setMessage(MSG_DAEMON_CONNECTED)
            return
        }
        activity.runOnUiThread { activateWithoutDaemon(activity, interactive) }
    }

    /**
     * The background counterpart of [runActivation]. With no daemon, the engineering-mode script
     * starts on the main thread and only when the accessibility service is connected; nothing here
     * opens a settings screen.
     */
    private fun runAutoActivation() {
        if (awaitAttach(DAEMON_BOOT_ATTACH_TIMEOUT_MS)) {
            setMessage(MSG_DAEMON_CONNECTED)
            return
        }
        main.post {
            if (DaemonRegistry.isConnected()) {
                setMessage(MSG_DAEMON_CONNECTED)
                return@post
            }
            val service = EngineerModeActivationService.current()
            if (service == null) {
                setMessage(MSG_NO_ACCESSIBILITY)
                return@post
            }
            if (!UnlockState.isScreenUnlocked(service)) {
                // Locked again while the probe ran; the next unlock completes the request.
                synchronized(autoStartLock) { autoStartPending = true }
                return@post
            }
            service.startActivation()
        }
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

    /**
     * Waits for the daemon's own bridge attach loop. The daemon retries once per second, so a short
     * wait covers an App restart while the daemon is still running; no cross-domain socket is used.
     * An attach call that has begun is waited for up to [ATTACHING_TIMEOUT_MS], because it hashes
     * the APK before it connects.
     */
    private fun awaitAttach(timeoutMs: Long): Boolean {
        val started = SystemClock.elapsedRealtime()
        while (true) {
            if (DaemonRegistry.isConnected()) {
                return true
            }
            val limit = if (DaemonRegistry.isAttaching()) ATTACHING_TIMEOUT_MS else timeoutMs
            val remaining = started + limit - SystemClock.elapsedRealtime()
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
    private const val DAEMON_BOOT_ATTACH_TIMEOUT_MS = 2_000L
    private const val ATTACHING_TIMEOUT_MS = 60_000L
    private const val ATTACH_POLL_MS = 100L
    private val USER_PRESENT_CHECKS_MS = longArrayOf(0L, 500L, 2_000L)
    private const val MSG_DAEMON_CONNECTED = "daemon 已连接"
    private const val MSG_NO_ACCESSIBILITY = "请先启用 tekit 无障碍服务"
    private const val MSG_LOCKED = "解锁后才能激活"
}
