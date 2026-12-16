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
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

/**
 * Entry point for starting tekit-daemon through an interactive or automatic activation.
 *
 * The interactive path ([activate]) waits briefly for a running daemon to attach and otherwise lets
 * the accessibility service drive the engineering-mode page; it opens the accessibility settings
 * when the service is missing.
 *
 * The automatic path ([autoActivate]) starts the engineering-mode page when the main-user
 * auto-activation mirror in `Settings.Global` is on, the managed-profile marker names a target
 * user, the current boot is not suppressed by a deliberate daemon stop, the accessibility service
 * is connected, the lock screen is dismissed, no daemon exists and [ActivationAttempts] has no
 * mark. The daemon is started for the marked user, never for the main user. Every activation and a
 * deliberate stop set the mark, so a failed or stopped daemon is not started again before the next
 * boot or update. A call that finds one condition missing does nothing.
 *
 * Both activation paths are gated by [RuntimeRole]. Only [RuntimeRole.COMPANION] may drive the
 * engineering-mode page; every other role returns without starting anything.
 *
 * Progress and the result are exposed here through the listener API and [message]/[isRunning].
 */
object ActivationController {
    fun interface Listener {
        fun onActivationChanged()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val inProgressLock = Any()
    private val main = Handler(Looper.getMainLooper())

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

    /** Whether one activation run is in progress. */
    fun isRunning(): Boolean = inProgress

    /**
     * Starts activation for a user action. A missing accessibility service opens the system
     * settings.
     *
     * Activation drives the engineering-mode page, which the lock screen covers; a request on a
     * locked device is refused with a message.
     */
    fun activate(activity: Activity) {
        val application = activity.application
        if (application is TekitApplication && application.role != RuntimeRole.COMPANION) {
            setMessage(activity.getString(R.string.activation_unavailable_role))
            return
        }
        if (!UnlockState.isScreenUnlocked(activity)) {
            setMessage(MSG_LOCKED)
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
                runActivation(activity)
            } finally {
                inProgress = false
                notifyListeners()
            }
        }
    }

    /** Arms the automatic path for a daemon that dies. */
    fun start() {
        DaemonRegistry.addListener { daemon -> if (daemon == null) autoActivate() }
    }

    /** Makes the automatic attempt when every condition of the class comment holds. */
    fun autoActivate() {
        val service = EngineerModeActivationService.current() ?: return
        if (roleOf(service) != RuntimeRole.COMPANION) return
        if (!mayAutoActivate(service) || !begin()) return
        thread(isDaemon = true, name = "tekit-auto-activation") {
            try {
                if (autoActivationEnabled(service) && confirmAbsent()) {
                    main.post(::startAutoActivation)
                }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "the automatic activation failed: ${failure.describe()}", failure)
            } finally {
                inProgress = false
                notifyListeners()
            }
        }
    }

    /**
     * The lock screen was dismissed. The keyguard state may trail the broadcast, so it is read again
     * shortly after.
     */
    fun onUserPresent() {
        val service = EngineerModeActivationService.current() ?: return
        if (roleOf(service) != RuntimeRole.COMPANION) return
        USER_PRESENT_CHECKS_MS.forEach { delayMs -> main.postDelayed(::autoActivate, delayMs) }
    }

    /** The conditions that can be read at once; they are checked before and after the probe. */
    private fun mayAutoActivate(service: EngineerModeActivationService): Boolean =
        roleOf(service) == RuntimeRole.COMPANION &&
            !DaemonRegistry.isConnected() &&
            UnlockState.isScreenUnlocked(service) &&
            !ActivationAttempts.attempted(service) &&
            CompanionTarget.managedUserId(service) != null &&
            !CompanionSuppression.suppressedForBoot(service)

    private fun roleOf(service: EngineerModeActivationService): RuntimeRole =
        (service.application as TekitApplication).role

    /** Reads the main-user auto-activation mirror written by the daemon's main-scope ensure. */
    private fun autoActivationEnabled(service: EngineerModeActivationService): Boolean {
        val value = try {
            Settings.Global.getString(
                service.contentResolver,
                Endpoints.AUTO_ACTIVATION_ENABLED_KEY,
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the auto activation setting: ${failure.describe()}", failure)
            null
        }
        return autoActivationFromMirror(value)
    }

    /**
     * Whether no daemon exists for [ABSENT_CONFIRM_MS] on end. One look is not enough: the lock is
     * free for a moment while one daemon hands over to another.
     */
    private fun confirmAbsent(): Boolean {
        val confirmedAt = SystemClock.elapsedRealtime() + ABSENT_CONFIRM_MS
        while (true) {
            if (DaemonRegistry.isConnected() || DaemonRegistry.isAttaching()) return false
            val presence = DaemonPresence.probe()
            if (presence != DaemonPresence.ABSENT) {
                Log.i(TAG, "not activating: the daemon is $presence")
                return false
            }
            if (SystemClock.elapsedRealtime() >= confirmedAt) return true
            Thread.sleep(ATTACH_POLL_MS)
        }
    }

    private fun startAutoActivation() {
        val service = EngineerModeActivationService.current() ?: return
        if (roleOf(service) != RuntimeRole.COMPANION) return
        if (!mayAutoActivate(service)) return
        Log.i(TAG, "starting the automatic activation")
        service.startActivation()
    }

    internal fun started() {
        setMessage("正在激活 daemon…")
    }

    internal fun finished(message: String) {
        setMessage(message)
    }

    private fun runActivation(activity: Activity) {
        if (awaitAttach(DAEMON_BOOT_ATTACH_TIMEOUT_MS)) {
            setMessage(MSG_DAEMON_CONNECTED)
            return
        }
        activity.runOnUiThread { activateWithoutDaemon(activity) }
    }

    /**
     * Handles the branch without a daemon on the main thread. The service is read here so
     * a service that disconnects while the probe runs is not driven after its death.
     */
    private fun activateWithoutDaemon(activity: Activity) {
        val service = EngineerModeActivationService.current()
        if (service == null) {
            setMessage(MSG_NO_ACCESSIBILITY)
            if (!activity.isFinishing && !activity.isDestroyed) {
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
    private const val ABSENT_CONFIRM_MS = 3_000L
    private val USER_PRESENT_CHECKS_MS = longArrayOf(0L, 500L, 2_000L)
    private const val MSG_DAEMON_CONNECTED = "daemon 已连接"
    private const val MSG_NO_ACCESSIBILITY = "请先启用 tekit 无障碍服务"
    private const val MSG_LOCKED = "解锁后才能激活"
}

/**
 * Whether the main-user auto-activation mirror enables automatic activation. The daemon writes
 * `1` or `0`; a missing or unrecognised value uses the AppConfig default of enabled.
 */
internal fun autoActivationFromMirror(value: String?): Boolean =
    when (value) {
        "0" -> false
        "1" -> true
        else -> true
    }
