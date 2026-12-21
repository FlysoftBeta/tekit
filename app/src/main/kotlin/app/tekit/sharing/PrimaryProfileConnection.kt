package app.tekit.sharing

import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.vpn.CompanionTunLease
import app.tekit.vpn.CoreBackhaul
import java.net.InetSocketAddress
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CompanionSession(val id: Long, val accessibilityConnected: Boolean)

/** Serves Primary's bridge and reads the Main User TUN from the current Companion peer. */
internal class PrimaryProfileConnection(
    private val sharing: PrimaryStatusSharing,
) : CoreBackhaul {
    private val mutableCompanionSession = MutableStateFlow<CompanionSession?>(null)

    /** Identifies the live Companion peer and its latest accessibility binding. */
    val companionSession: StateFlow<CompanionSession?> = mutableCompanionSession.asStateFlow()
    override val companionSessionIds: Flow<Long?> = companionSession.map { it?.id }

    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Grant checks precede this lock so local expiry can run even when Android's grant check stalls.
    private val peerLock = Any()
    private var currentPeer: CompanionPeer? = null
    private var bindAttempt = 0L
    private var invalidatedThroughAttempt = 0L
    private var lastBoundAttempt = 0L

    /** Retains the last accepted ID even if a short-lived peer disconnects between observations. */
    val lastCompanionSessionId: Long get() = synchronized(peerLock) { lastBoundAttempt }

    @Volatile
    private var coreTun = CORE_STOPPED

    override fun reportCoreTun(ready: Boolean, token: String?) {
        coreTun = if (ready) token ?: CORE_READY else CORE_STOPPED
    }

    fun monitor() {
        worker.launch {
            monitorPrimaryProfile(::localPeer) { peer ->
                withContext(Dispatchers.IO) { validatePeer(peer) }
            }
        }
    }

    fun onManagementLost() {
        val detached = synchronized(peerLock) {
            invalidatedThroughAttempt = bindAttempt
            clearPeer()
        }
        if (detached != null) worker.launch { detached.unlink() }
    }

    /** Binds or refreshes the Companion endpoint and returns its preferences and core TUN status. */
    fun syncCompanion(
        connectionId: String,
        nonce: String,
        companion: ICompanionEndpoint,
        accessibilityConnected: Boolean,
    ): PrimarySyncReply? {
        if (!matchesStatusPeer(Process.myUid(), Binder.getCallingUid(), Endpoints.USER_ID) ||
            !validNonce(nonce)
        ) return null

        val binder = companion.asBinder()
        val (peer, isNewPeer) = synchronized(peerLock) {
            val existing = currentPeer?.takeIf {
                it.connectionId == connectionId && it.nonce == nonce && it.binder === binder
            }
            if (existing != null) existing to false
            else CompanionPeer(companion, connectionId, nonce, ++bindAttempt) to true
        }
        if (!peer.isActive()) {
            if (!isNewPeer) dropPeer(peer)
            return null
        }
        if (isNewPeer && !runCatching { peer.binder.linkToDeath(peer, 0) }.isSuccess) return null

        var detached: CompanionPeer? = null
        var reply: PrimarySyncReply? = null
        try {
            reply = sharing.finishSync(connectionId) { preferences ->
                synchronized(peerLock) {
                    val ownsAttempt = if (isNewPeer) {
                        peer.sessionId > maxOf(lastBoundAttempt, invalidatedThroughAttempt)
                    } else {
                        currentPeer === peer
                    }
                    if (!ownsAttempt) return@synchronized null
                    if (preferences == null || !peer.binder.isBinderAlive ||
                        !peer.deadline.refresh(SystemClock.elapsedRealtime())
                    ) {
                        if (!isNewPeer) detached = clearPeer()
                        return@synchronized null
                    }
                    if (isNewPeer) {
                        detached = currentPeer
                        currentPeer = peer
                        lastBoundAttempt = peer.sessionId
                    }
                    mutableCompanionSession.value = CompanionSession(peer.sessionId, accessibilityConnected)
                    val tun = coreTun
                    PrimarySyncReply(
                        preferences,
                        if (tun == CORE_STOPPED || peer.matchesTunSession(tun)) tun else CORE_READY,
                    )
                }
            }
            return reply
        } finally {
            if (isNewPeer && reply == null) peer.unlink()
            detached?.unlink()
        }
    }

    /** Called by PrimaryStatusSharing with the grant locked and local reads blocked. */
    fun withdrawCompanion(connectionId: String) {
        val detached = synchronized(peerLock) {
            if (currentPeer?.connectionId != connectionId) return
            clearPeer()
        }
        detached?.unlink()
    }

    fun hasActiveCompanion(connectionId: String, nonce: String): Boolean {
        val peer = activePeer()?.takeIf { it.connectionId == connectionId && it.nonce == nonce }
            ?: return false
        if (!peer.isActive()) {
            dropPeer(peer)
            return false
        }
        return activePeer() === peer
    }

    override fun take(sessionId: Long): CompanionTunLease? {
        val peer = localPeer()?.takeIf { it.sessionId == sessionId && validatePeer(it) } ?: return null
        val token = arrayOfNulls<String>(1)
        val fd = runCatching { peer.endpoint.take(token) }.getOrElse {
            dropPeer(peer)
            return null
        } ?: return null
        val tag = token[0]
        if (tag == null || !peer.matchesTunSession(tag) || !validatePeer(peer)) {
            closeTunDescriptor(fd)
            return null
        }
        return CompanionTunLease(fd, tag)
    }

    override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? {
        val sourceBytes = source.address?.address ?: return null
        val targetBytes = target.address?.address ?: return null
        val mountedToken = coreTun
        val peer = localPeer()?.takeIf { it.matchesTunSession(mountedToken) && validatePeer(it) } ?: return null
        if (coreTun != mountedToken) return null
        val answer = runCatching {
            peer.endpoint.resolve(mountedToken, protocol, sourceBytes, source.port, targetBytes, target.port)
        }.getOrElse {
            dropPeer(peer)
            return null
        }
        return answer?.takeIf { validatePeer(peer) && coreTun == mountedToken }
    }

    private fun isConnectionActive(connectionId: String): Boolean = withLocalStatusIdentity {
        profileConnectionActive(connectionId) { sharing.connectionId() }
    }

    private fun activePeer(): CompanionPeer? = localPeer()?.takeIf { validatePeer(it) }

    private fun localPeer(): CompanionPeer? {
        val expired = synchronized(peerLock) {
            val peer = currentPeer ?: return null
            if (peer.deadline.isFresh(SystemClock.elapsedRealtime())) return peer
            clearPeer()
            peer
        }
        expired.unlink()
        return null
    }

    private fun validatePeer(peer: CompanionPeer): Boolean {
        val active = peer.binder.isBinderAlive && isConnectionActive(peer.connectionId)
        synchronized(peerLock) {
            if (currentPeer !== peer) return false
            if (active && peer.deadline.isFresh(SystemClock.elapsedRealtime())) return true
            clearPeer()
        }
        peer.unlink()
        return false
    }

    private fun dropPeer(peer: CompanionPeer) {
        synchronized(peerLock) {
            if (currentPeer !== peer) return
            clearPeer()
        }
        peer.unlink()
    }

    private fun clearPeer(): CompanionPeer? {
        val peer = currentPeer
        currentPeer = null
        mutableCompanionSession.value = null
        return peer
    }

    private inner class CompanionPeer(
        val endpoint: ICompanionEndpoint,
        val connectionId: String,
        val nonce: String,
        val sessionId: Long,
    ) : IBinder.DeathRecipient {
        val binder: IBinder get() = endpoint.asBinder()
        val deadline = ProfileSyncDeadline(SystemClock.elapsedRealtime())
        override fun binderDied() = dropPeer(this)
        fun unlink() { binder.unlinkToDeath(this, 0) }

        fun matchesTunSession(token: String): Boolean = token.startsWith("$nonce/")

        fun isActive(): Boolean =
            runCatching { withLocalStatusIdentity { endpoint.isActive(nonce) } }.getOrDefault(false)
    }
}

/** Checks the peer's local deadline while at most one Android grant read is in flight. */
internal suspend fun <Peer : Any> monitorPrimaryProfile(
    localPeer: () -> Peer?,
    checkGrant: suspend (Peer) -> Unit,
) = coroutineScope {
    var grantCheck: Job? = null
    while (true) {
        val peer = localPeer()
        if (peer != null && grantCheck?.isCompleted != false) {
            grantCheck = launch { checkGrant(peer) }
        }
        delay(PROFILE_REFRESH_INTERVAL_MS)
    }
}

private fun validNonce(value: String): Boolean =
    value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

/** A missed sync expires the peer even when the Binder remains alive. Lock at the call site. */
internal class ProfileSyncDeadline(private var lastSyncAt: Long) {
    fun isFresh(now: Long): Boolean = profileResponseFresh(lastSyncAt, now)

    fun refresh(now: Long): Boolean {
        if (!isFresh(now)) return false
        lastSyncAt = now
        return true
    }
}
