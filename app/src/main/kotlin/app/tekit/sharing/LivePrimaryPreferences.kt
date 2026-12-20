package app.tekit.sharing

import android.os.IBinder
import app.tekit.state.SharedPrimaryPreferences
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
    fun open(uri: String, grant: StatusGrant, bridge: IPrimaryBridge, isGrantActive: () -> Boolean): Connection =
        Connection(uri, grant, bridge, isGrantActive).also {
            current = it
            mutablePreferences.value = null
        }

    @Synchronized
    fun liveConnection(): Connection? = current?.takeIf { mutablePreferences.value != null && it.binder.isBinderAlive }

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

        fun matchesVpnIntent(wanted: Boolean): Boolean = synchronized(this@PrimaryPreferenceSync) {
            current === this && mutablePreferences.value?.vpnWanted == wanted && binder.isBinderAlive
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

        fun readPreferences(): SharedPrimaryPreferences? = companionStatusOperation(null) {
            if (!isGrantActive() || !isLive()) return@companionStatusOperation null
            bridge.readPreferences()?.let(::decodeStatusValues)?.takeIf { isGrantActive() && isLive() }
        }

        fun isLive(): Boolean = liveConnection() === this

        fun isOpen(): Boolean = synchronized(this@PrimaryPreferenceSync) { current === this }

        /** The selected peer applies its TUN status before publishing preferences. */
        fun acceptSync(
            reply: PrimarySyncReply,
            lastResponseAt: Long,
            now: () -> Long,
            applyCoreTun: (Long) -> Unit,
        ): Boolean = synchronized(this@PrimaryPreferenceSync) {
            if (current !== this || !binder.isBinderAlive) return@synchronized false
            val acceptedAt = now()
            if (!profileResponseFresh(lastResponseAt, acceptedAt)) return@synchronized false
            applyCoreTun(acceptedAt)
            mutablePreferences.value = reply.preferences
            true
        }

        fun close() = synchronized(this@PrimaryPreferenceSync) {
            if (current === this) clear()
        }
    }
}

internal data class PrimarySyncReply(val preferences: SharedPrimaryPreferences, val coreTun: String)
