package app.tekit.sharing

import android.os.IBinder
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.PrimaryConnection
import app.tekit.vpn.PrimaryStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val primaryPreferenceSync = PrimaryPreferenceSync()
internal val livePrimaryPreferences: StateFlow<SharedPrimaryPreferences?> = primaryPreferenceSync.preferences

/** Owns Companion's current Primary Binder and its synchronized preferences. */
internal class PrimaryPreferenceSync {
    private val mutablePreferences = MutableStateFlow<SharedPrimaryPreferences?>(null)
    val preferences = mutablePreferences.asStateFlow()
    private var current: Connection? = null

    @Synchronized
    fun open(uri: String, bridge: IPrimaryBridge, isGrantActive: () -> Boolean): Connection =
        Connection(uri, bridge, isGrantActive).also {
            current = it
            mutablePreferences.value = null
        }

    @Synchronized
    fun liveConnection(uri: String): Connection? = current?.takeIf {
        it.uri == uri && mutablePreferences.value != null
    }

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
        private val bridge: IPrimaryBridge,
        private val isGrantActive: () -> Boolean,
    ) : PrimaryConnection {
        override val binder: IBinder get() = bridge.asBinder()

        override fun sync(nonce: String, companion: IBinder): PrimaryStatus? {
            if (!isCurrent()) return null
            val status = companionStatusOperation(null) {
                val reply = bridge.sync(nonce, companion) ?: return@companionStatusOperation null
                val preferences = reply.getLongArray(SYNC_PREFERENCES)?.let(::decodeStatusValues)
                    ?: return@companionStatusOperation null
                val coreTun = reply.getString(SYNC_CORE_TUN) ?: return@companionStatusOperation null
                if (!binder.isBinderAlive || !isGrantActive()) return@companionStatusOperation null
                PrimaryStatus(coreTun, preferences.vpnWanted).takeIf { publish(preferences) }
            }
            if (status == null) close()
            return status
        }

        fun readPreferences(): SharedPrimaryPreferences? = companionStatusOperation(null) {
            if (!isGrantActive() || !isLive()) return@companionStatusOperation null
            bridge.readPreferences()?.let(::decodeStatusValues)?.takeIf { isGrantActive() && isLive() }
        }

        private fun isCurrent(): Boolean = synchronized(this@PrimaryPreferenceSync) { current === this }

        private fun isLive(): Boolean = binder.isBinderAlive && liveConnection(uri) === this

        fun publish(preferences: SharedPrimaryPreferences): Boolean = synchronized(this@PrimaryPreferenceSync) {
            if (current !== this) return@synchronized false
            mutablePreferences.value = preferences
            true
        }

        override fun close() = synchronized(this@PrimaryPreferenceSync) {
            if (current === this) clear()
        }
    }
}
