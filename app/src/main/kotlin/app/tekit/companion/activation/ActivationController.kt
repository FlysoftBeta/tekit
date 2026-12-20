package app.tekit.companion.activation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import app.tekit.EngineerModeActivationService
import app.tekit.ManagedProfilePointer
import app.tekit.ManagementAuthority
import app.tekit.TekitApplication
import app.tekit.UnlockState
import app.tekit.ipc.DaemonPresence
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryPreferenceSync
import kotlin.concurrent.thread

/**
 * Entry point for starting tekit-daemon through automatic activation.
 *
 * Automatic activation requires an enabled Main User mirror and a fresh, authorized read of
 * Primary's enabled preference through the live connection. At dispatch, the same connection,
 * service and selected profile must still be current and Companion must have management authority.
 *
 * [started] and [finished] record the activation service's progress and outcome.
 */
object ActivationController {
    private val companionRuntime
        get() = (EngineerModeActivationService.current()?.application as? TekitApplication)?.companionRuntime

    private val inProgressLock = Any()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var inProgress = false

    /** Arms the automatic path after unlock and when the daemon dies. */
    fun start(context: Context) {
        DaemonRegistry.addListener { daemon -> if (daemon == null) autoActivate() }
        UnlockState.runWhenUnlocked(context) { autoActivate() }
    }

    /** Makes the automatic attempt when every condition of the class comment holds. */
    fun autoActivate() {
        val connection = companionRuntime?.liveConnection() ?: return
        autoActivate(connection)
    }

    private fun autoActivate(connection: PrimaryPreferenceSync.Connection) {
        if (!autoActivationEnabled(connection)) return
        val service = EngineerModeActivationService.current() ?: return
        val profile = ManagedProfilePointer.read(service) ?: return
        if (!mayAutoActivate(service) || !begin()) return
        thread(isDaemon = true, name = "tekit-auto-activation") {
            try {
                if (!autoActivationEnabled(connection) || readMirror(service) != "1" ||
                    !confirmAbsent(connection)
                ) return@thread
                if (!autoActivationEnabled(connection)) return@thread
                val primaryAutoActivation = connection.readPreferences()?.autoActivation
                if (automaticActivationAllowedByPreferences(readMirror(service), primaryAutoActivation) &&
                    autoActivationEnabled(connection)
                ) {
                    main.post { startAutoActivation(service, profile, connection) }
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
        val connection = companionRuntime?.liveConnection() ?: return
        if (!autoActivationEnabled(connection) || EngineerModeActivationService.current() == null) return
        USER_PRESENT_CHECKS_MS.forEach { delayMs -> main.postDelayed({ autoActivate(connection) }, delayMs) }
    }

    private fun autoActivationEnabled(connection: PrimaryPreferenceSync.Connection): Boolean =
        companionRuntime?.livePrimaryPreferences?.value?.autoActivation == true && connection.isLive()

    /** Local conditions checked before the probe and again at dispatch. */
    private fun mayAutoActivate(service: EngineerModeActivationService): Boolean =
        !DaemonRegistry.isConnected() &&
            UnlockState.isScreenUnlocked(service) &&
            !ActivationAttempts.attempted(service) &&
            !CompanionSuppression.suppressedForBoot(service)

    /** Reads the main-user auto-activation mirror written by the daemon's main-scope ensure. */
    private fun readMirror(service: EngineerModeActivationService): String? =
        try {
            Settings.Global.getString(
                service.contentResolver,
                Endpoints.AUTO_ACTIVATION_ENABLED_KEY,
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the auto activation setting: ${failure.describe()}", failure)
            null
        }

    /**
     * Whether no daemon exists for [ABSENT_CONFIRM_MS] on end. One look is not enough: the lock is
     * free for a moment while one daemon hands over to another.
     */
    private fun confirmAbsent(connection: PrimaryPreferenceSync.Connection): Boolean {
        val confirmedAt = SystemClock.elapsedRealtime() + ABSENT_CONFIRM_MS
        while (true) {
            if (!autoActivationEnabled(connection) ||
                DaemonRegistry.isConnected() || DaemonRegistry.isAttaching()
            ) return false
            val presence = DaemonPresence.probe()
            if (presence != DaemonPresence.ABSENT) {
                Log.i(TAG, "not activating: the daemon is $presence")
                return false
            }
            if (SystemClock.elapsedRealtime() >= confirmedAt) return true
            Thread.sleep(ATTACH_POLL_MS)
        }
    }

    private fun startAutoActivation(
        service: EngineerModeActivationService,
        profile: Int,
        connection: PrimaryPreferenceSync.Connection,
    ) {
        if (!autoActivationEnabled(connection) ||
            EngineerModeActivationService.current() !== service || !mayAutoActivate(service)
        ) return
        val authorized = queuedActivationStillAuthorized(
            companionAllowed = ManagementAuthority(service).companionAllowed(),
            requestedProfile = profile,
            selectedProfile = ManagedProfilePointer.read(service),
            mirror = readMirror(service),
            primaryAutoActivation = companionRuntime?.livePrimaryPreferences?.value?.autoActivation,
            primaryConnectionIsLive = connection.isLive(),
        )
        if (!authorized || DaemonRegistry.isAttaching()) return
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

internal fun automaticActivationAllowedByPreferences(mirror: String?, primaryAutoActivation: Boolean?): Boolean =
    mirror == "1" && primaryAutoActivation == true

internal fun queuedActivationStillAuthorized(
    companionAllowed: Boolean,
    requestedProfile: Int,
    selectedProfile: Int?,
    mirror: String?,
    primaryAutoActivation: Boolean?,
    primaryConnectionIsLive: Boolean,
): Boolean =
    primaryConnectionIsLive && companionAllowed && selectedProfile == requestedProfile &&
        automaticActivationAllowedByPreferences(mirror, primaryAutoActivation)
