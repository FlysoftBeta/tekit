package app.tekit.sharing

import android.os.IBinder
import androidx.annotation.VisibleForTesting
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.ForwarderBackhaul
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Owns the selected Companion connection and its synchronized preferences. */
internal class PrimaryPreferenceSync(
    private val now: () -> Long,
    private val accessibilityConnected: () -> Boolean,
) {
    private val mutablePreferences = MutableStateFlow<SharedPrimaryPreferences?>(null)
    val preferences = mutablePreferences.asStateFlow()
    private val lock = Any()
    private var current: Connection? = null
    private var managementGeneration = 0L

    interface Endpoint : ForwarderBackhaul, Closeable {
        val callback: ICompanionEndpoint

        /** Applies the core status under the connection lock and returns any withdrawn publication. */
        fun applyCoreTun(reply: PrimarySyncReply): Closeable?
    }

    fun open(
        uri: String,
        grant: StatusGrant,
        bridge: IPrimaryBridge,
        expectedManagementGeneration: Long,
        createEndpoint: (Connection) -> Endpoint,
        canSelect: (Connection) -> Boolean,
        selectWithGrant: (() -> Boolean) -> Boolean,
        isGrantActive: () -> Boolean,
    ): Connection? {
        val connection = Connection(uri, grant, bridge, isGrantActive, createEndpoint)
        val linked = companionStatusOperation(false) {
            connection.binder.linkToDeath(connection, 0)
            true
        }
        if (!linked) {
            connection.endpoint.close()
            return null
        }

        var displaced: Connection? = null
        var installed = false
        try {
            val selected = selectWithGrant {
                synchronized(lock) {
                    if (expectedManagementGeneration != managementGeneration || !connection.binder.isBinderAlive ||
                        !canSelect(connection)
                    ) {
                        return@synchronized false
                    }
                    displaced = current
                    current = connection
                    installed = true
                    mutablePreferences.value = null
                    true
                }
            }
            return connection.takeIf { selected }
        } finally {
            displaced?.release()
            if (!installed) connection.release()
        }
    }

    /** Checks the selected connection's Binder and deadline without querying the URI grant. */
    fun currentConnection(): Connection? = synchronized(lock) { current }?.takeIf { it.isOpen() }

    fun liveConnection(): Connection? = synchronized(lock) { current }?.takeIf { it.isLive() }

    /** Capture before querying the Provider so results crossing a local authority loss cannot select a peer. */
    fun currentManagementGeneration(): Long = synchronized(lock) { managementGeneration }

    fun onManagementLost(worker: CoroutineScope) {
        val detached = synchronized(lock) {
            managementGeneration++
            detachLocked()
        }
        if (detached != null) worker.launch { detached.release() }
    }

    fun revoke(uri: String) {
        val detached = synchronized(lock) {
            if (current?.uri == uri) detachLocked() else null
        }
        detached?.release()
    }

    private fun detachLocked(): Connection? {
        val detached = current
        current = null
        mutablePreferences.value = null
        return detached
    }

    inner class Connection internal constructor(
        val uri: String,
        val grant: StatusGrant,
        private val bridge: IPrimaryBridge,
        private val isGrantActive: () -> Boolean,
        createEndpoint: (Connection) -> Endpoint,
    ) : IBinder.DeathRecipient {
        val binder: IBinder = bridge.asBinder()
        val nonce: String = UUID.randomUUID().toString()
        private var lastResponseAt = now()
        val endpoint = createEndpoint(this)

        /** Checks the Binder lifetime and synchronized intent. */
        fun matchesVpnIntent(wanted: Boolean): Boolean = withVpnIntent(wanted) { true } == true

        /** Checks the local grant as well as the intent for Companion policy and startup. */
        fun canApplyVpnIntent(wanted: Boolean): Boolean = checkWithGrant { matchesVpnIntent(wanted) }

        fun sync(): Boolean {
            if (!hasOpenGrant()) return false
            val reply = companionStatusOperation(null) {
                val result = bridge.sync(nonce, endpoint.callback, accessibilityConnected())
                    ?: return@companionStatusOperation null
                val preferences = result.getLongArray(SYNC_PREFERENCES)?.let(::decodeStatusValues)
                    ?: return@companionStatusOperation null
                val coreTun = result.getString(SYNC_CORE_TUN) ?: return@companionStatusOperation null
                if (coreTun != CORE_STOPPED && coreTun != CORE_READY && !coreTun.startsWith("$nonce/")) {
                    return@companionStatusOperation null
                }
                PrimarySyncReply(preferences, coreTun)
            }
            if (reply == null) {
                close()
                return false
            }
            return hasOpenGrant() && acceptSync(reply)
        }

        /** Rechecks the selected profile and persisted URI before acting on a live snapshot. */
        fun hasCurrentGrant(): Boolean = checkWithGrant(::isLive)

        fun hasOpenGrant(): Boolean = checkWithGrant(::isOpen)

        fun synchronizedPreferences(): SharedPrimaryPreferences? {
            if (!hasCurrentGrant()) return null
            return withOpen { mutablePreferences.value }
        }

        fun readPreferences(): SharedPrimaryPreferences? =
            requestFromLiveBridge {
                bridge.readPreferences(nonce)?.let(::decodeStatusValues)
            }?.takeIf { hasCurrentGrant() }

        fun openDock(): Boolean = requestFromLiveBridge { bridge.openDock(nonce) } ?: false

        private inline fun <T : Any> requestFromLiveBridge(request: () -> T?): T? {
            if (!hasCurrentGrant()) return null
            val result = companionStatusOperation(null, request)
            if (result == null) close()
            return result
        }

        private inline fun checkWithGrant(stillCurrent: () -> Boolean): Boolean {
            if (!stillCurrent()) return false
            if (!companionStatusOperation(false, isGrantActive)) {
                close()
                return false
            }
            return stillCurrent()
        }

        fun isLive(): Boolean = withOpen { mutablePreferences.value != null } == true

        fun isOpen(): Boolean = withOpen { true } == true

        fun <T> withVpnIntent(wanted: Boolean, use: (Long) -> T): T? = withOpen { time ->
            if (mutablePreferences.value?.vpnWanted == wanted) use(time) else null
        }

        fun <T> withOpen(use: (Long) -> T): T? {
            var detached: Connection? = null
            try {
                return synchronized(lock) {
                    if (current !== this) return@synchronized null
                    val time = now()
                    if (binder.isBinderAlive && profileResponseFresh(lastResponseAt, time)) {
                        return@synchronized use(time)
                    }
                    detached = detachLocked()
                    null
                }
            } finally {
                detached?.release()
            }
        }

        /** Applies the core status before publishing the preferences from the same reply. */
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun acceptSync(reply: PrimarySyncReply): Boolean {
            var withdrawn: Closeable? = null
            val accepted = withOpen { acceptedAt ->
                withdrawn = endpoint.applyCoreTun(reply)
                lastResponseAt = acceptedAt
                mutablePreferences.value = reply.preferences
                true
            }
            withdrawn?.close()
            return accepted == true
        }

        override fun binderDied() = close()

        fun close() {
            val detached = synchronized(lock) {
                if (current === this) detachLocked() else null
            }
            detached?.release()
        }

        /** Called by the owner of a detached, or never selected, connection. */
        internal fun release() {
            try {
                binder.unlinkToDeath(this, 0)
            } finally {
                endpoint.close()
            }
        }
    }
}

/** Advances local expiry and allows a replacement while an expired attempt is in flight. */
internal class CompanionRefreshes(
    private val scope: CoroutineScope,
    private val currentConnection: () -> PrimaryPreferenceSync.Connection?,
    private val now: () -> Long,
) {
    private val attempts = mutableListOf<Attempt>()

    /** Returns whether the monitor should wait for another tick. */
    fun tick(grantPresent: Boolean, refresh: suspend (Attempt) -> Unit): Boolean {
        // Run the local expiry check even when both refresh slots are occupied.
        val connection = currentConnection()
        if (!grantPresent) return connection != null

        attempts.removeAll { it.job.isCompleted }
        if (attempts.size >= 2 || attempts.any { it.isActive() }) return true

        val attempt = Attempt(now)
        attempt.job = scope.launch { refresh(attempt) }
        attempts += attempt
        return true
    }

    class Attempt(private val now: () -> Long) {
        lateinit var job: Job
        private val startedAt = now()
        private var connection: PrimaryPreferenceSync.Connection? = null

        @Synchronized
        fun isOpening(): Boolean = connection == null && profileResponseFresh(startedAt, now())

        @Synchronized
        fun tryBind(connection: PrimaryPreferenceSync.Connection): Boolean {
            if (!isOpening()) return false
            this.connection = connection
            return true
        }

        fun isActive(): Boolean {
            val bound = synchronized(this) {
                connection ?: return isOpening()
            }
            // Selecting a connection takes the connection lock before binding the attempt.
            return bound.isOpen()
        }
    }
}
