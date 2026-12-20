package app.tekit.sharing

import android.os.IBinder
import android.os.SystemClock
import app.tekit.state.SharedPrimaryPreferences
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal val primaryPreferenceSync = PrimaryPreferenceSync(SystemClock::elapsedRealtime)
internal val livePrimaryPreferences: StateFlow<SharedPrimaryPreferences?> = primaryPreferenceSync.preferences

/** Owns Companion's current Primary Binder and its synchronized preferences. */
internal class PrimaryPreferenceSync(private val now: () -> Long) {
    private val mutablePreferences = MutableStateFlow<SharedPrimaryPreferences?>(null)
    val preferences = mutablePreferences.asStateFlow()
    private var current: Connection? = null

    @Synchronized
    fun open(uri: String, grant: StatusGrant, bridge: IPrimaryBridge, isGrantActive: () -> Boolean): Connection =
        Connection(uri, grant, bridge, isGrantActive).also {
            current = it
            mutablePreferences.value = null
        }

    @Synchronized
    fun liveConnection(): Connection? = current?.takeIf { it.isLive() }

    @Synchronized
    fun revoke(uri: String) {
        if (current?.uri == uri) clear()
    }

    private fun clear() {
        current = null
        mutablePreferences.value = null
    }

    inner class Connection internal constructor(
        val uri: String,
        val grant: StatusGrant,
        private val bridge: IPrimaryBridge,
        private val isGrantActive: () -> Boolean,
    ) {
        val binder: IBinder get() = bridge.asBinder()
        val nonce: String = UUID.randomUUID().toString()
        private var lastResponseAt = now()

        /** Checks the Binder lifetime and synchronized intent. */
        fun matchesVpnIntent(wanted: Boolean): Boolean = synchronized(this@PrimaryPreferenceSync) {
            isOpenAt(now()) && mutablePreferences.value?.vpnWanted == wanted
        }

        /** Checks the local grant as well as the intent for Companion policy and startup. */
        fun canApplyVpnIntent(wanted: Boolean): Boolean = checkWithGrant { matchesVpnIntent(wanted) }

        fun sync(companion: ICompanionEndpoint): PrimarySyncReply? = companionStatusOperation(null) {
            if (!isOpen()) return@companionStatusOperation null
            val reply = bridge.sync(nonce, companion) ?: return@companionStatusOperation null
            val preferences = reply.getLongArray(SYNC_PREFERENCES)?.let(::decodeStatusValues)
                ?: return@companionStatusOperation null
            val coreTun = reply.getString(SYNC_CORE_TUN) ?: return@companionStatusOperation null
            if (coreTun != CORE_STOPPED && coreTun != CORE_READY && !coreTun.startsWith("$nonce/")) {
                return@companionStatusOperation null
            }
            PrimarySyncReply(preferences, coreTun)
        }

        fun readPreferences(): SharedPrimaryPreferences? {
            if (!checkWithGrant(::isLive)) return null
            val preferences = companionStatusOperation(null) {
                bridge.readPreferences()?.let(::decodeStatusValues)
            }
            if (preferences == null) close()
            return preferences?.takeIf { checkWithGrant(::isLive) }
        }

        fun openDock(): Boolean {
            if (!checkWithGrant(::isLive)) return false
            return companionStatusOperation(false) { bridge.openDock(nonce) }
        }

        private inline fun checkWithGrant(stillCurrent: () -> Boolean): Boolean {
            if (!stillCurrent()) return false
            if (!companionStatusOperation(false, isGrantActive)) {
                close()
                return false
            }
            return stillCurrent()
        }

        fun isLive(): Boolean = synchronized(this@PrimaryPreferenceSync) {
            isOpenAt(now()) && mutablePreferences.value != null
        }

        fun isOpen(): Boolean = synchronized(this@PrimaryPreferenceSync) { isOpenAt(now()) }

        private fun isOpenAt(time: Long): Boolean {
            if (current !== this) return false
            if (binder.isBinderAlive && profileResponseFresh(lastResponseAt, time)) return true
            clear()
            return false
        }

        /** The selected peer applies its TUN status before publishing preferences. */
        fun acceptSync(
            reply: PrimarySyncReply,
            applyCoreTun: () -> Unit,
        ): Boolean = synchronized(this@PrimaryPreferenceSync) {
            val acceptedAt = now()
            if (!isOpenAt(acceptedAt)) return@synchronized false
            applyCoreTun()
            lastResponseAt = acceptedAt
            mutablePreferences.value = reply.preferences
            true
        }

        fun close() = synchronized(this@PrimaryPreferenceSync) {
            if (current === this) clear()
        }
    }
}

internal data class PrimarySyncReply(val preferences: SharedPrimaryPreferences, val coreTun: String)

/** Allows a replacement while a detached Binder call is still in flight. Used only by the monitor. */
internal class CompanionRefreshes(private val scope: CoroutineScope) {
    private val attempts = mutableListOf<Attempt>()

    fun tick(refresh: suspend (bind: (PrimaryPreferenceSync.Connection) -> Unit) -> Unit) {
        attempts.removeAll { it.job.isCompleted }
        // An attempt without a connection is still opening it and cannot be replaced.
        if (attempts.size >= 2 || attempts.any { it.connection?.isOpen() != false }) return

        val attempt = Attempt()
        attempt.job = scope.launch { refresh { attempt.connection = it } }
        attempts += attempt
    }

    private class Attempt {
        lateinit var job: Job
        @Volatile var connection: PrimaryPreferenceSync.Connection? = null
    }
}
