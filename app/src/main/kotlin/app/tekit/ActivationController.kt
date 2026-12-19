package app.tekit

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlin.concurrent.thread

/**
 * Entry point for starting tekit-daemon through automatic activation.
 *
 * The automatic path ([autoActivate]) starts the engineering-mode page when the main-user
 * auto-activation mirror in `Settings.Global` is `1`, the managed-profile marker names a target
 * user, the current boot is not suppressed by a deliberate daemon stop, the accessibility service
 * is connected, the lock screen is dismissed, no daemon exists and [ActivationAttempts] has no
 * mark. The daemon is started for the marked user, never for the main user. Every activation and a
 * deliberate stop set the mark, so a failed or stopped daemon is not started again before the next
 * boot or update. A call that finds one condition missing does nothing.
 *
 * Only [RuntimeRole.COMPANION] may drive the engineering-mode page; every other role returns
 * without starting anything.
 *
 * [started] and [finished] record the activation service's progress and outcome.
 */
object ActivationController {
    private val inProgressLock = Any()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var inProgress = false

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
        Log.i(TAG, "the activation started")
    }

    internal fun finished(message: String) {
        Log.i(TAG, "the activation finished: $message")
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

    private const val TAG = "ActivationController"
    private const val ATTACH_POLL_MS = 100L
    private const val ABSENT_CONFIRM_MS = 3_000L
    private val USER_PRESENT_CHECKS_MS = longArrayOf(0L, 500L, 2_000L)
}

/**
 * Whether the main-user auto-activation mirror enables automatic activation. The daemon's main
 * ensure writes `1` for enabled and `0` for disabled; a missing or unrecognised value is disabled.
 * The AppConfig default of enabled is the product intent the daemon mirrors; the Companion follows
 * only the mirror value written back.
 */
internal fun autoActivationFromMirror(value: String?): Boolean = value == "1"
