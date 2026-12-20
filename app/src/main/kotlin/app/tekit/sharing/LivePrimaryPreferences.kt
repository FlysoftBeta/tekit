package app.tekit.sharing

import android.os.IBinder
import android.os.SystemClock
import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
        private var lastResponseAt = now()

        fun matchesVpnIntent(wanted: Boolean): Boolean = synchronized(this@PrimaryPreferenceSync) {
            isOpenAt(now()) && mutablePreferences.value?.vpnWanted == wanted
        }

        fun sync(nonce: String, companion: IBinder): PrimarySyncReply? = companionStatusOperation(null) {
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
            if (!isLive()) return null
            val preferences = companionStatusOperation(null) {
                if (!isGrantActive() || !isLive()) return@companionStatusOperation null
                val decoded = bridge.readPreferences()?.let(::decodeStatusValues)
                    ?: return@companionStatusOperation null
                decoded.takeIf { isGrantActive() && isLive() }
            }
            if (preferences == null) close()
            return preferences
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
