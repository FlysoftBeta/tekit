package app.tekit.sharing

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import app.tekit.vpn.ConnectionOwners
import app.tekit.vpn.ForwarderBackhaul
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Synchronizes Companion with Primary and publishes the Main User TUN. */
internal class CompanionProfileConnection(
    context: Context,
    private val access: ProfileStatusAccess,
) : ForwarderBackhaul {
    private val sharing by lazy { CompanionStatusSharing(context) }

    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val lease = PublishedTun<ParcelFileDescriptor, ConnectionOwners>(
        openOwnerLookup = { ConnectionOwners(context) },
        closeOwnerLookup = { lookup ->
            withLocalStatusIdentity {
                runCatching { lookup.close() }
                    .onFailure { Log.w(TAG, "Could not unregister the Main User package observer", it) }
            }
        },
    )
    private var currentPeer: CompanionEndpoint? = null
    private var backhaulRetry: BackhaulRetry? = null

    fun monitor() {
        worker.launch {
            val refreshes = CompanionRefreshes(worker, SystemClock::elapsedRealtime)
            sharing.savedGrantPresence().collectLatest { present ->
                activePeer()
                if (!present) return@collectLatest
                while (true) {
                    refreshes.tick { refreshPeer(it) }
                    delay(PROFILE_REFRESH_INTERVAL_MS)
                    activePeer()
                }
            }
        }
    }

    private fun refreshPeer(attempt: CompanionRefreshes.Attempt) {
        val existing = synchronized(lock) { currentPeer }
        val peer = if (existing == null) {
            openPeer(attempt) ?: return
        } else {
            if (!attempt.tryBind(existing.remote)) return
            if (!existing.isActive()) {
                dropPeer(existing)
                return
            }
            existing
        }
        val reply = peer.remote.sync(peer)
        if (reply == null || !peer.isActive()) {
            dropPeer(peer)
            return
        }
        val applied = synchronized(lock) {
            currentPeer === peer && peer.accept(reply)
        }
        if (!applied) dropPeer(peer)
    }

    private fun openPeer(attempt: CompanionRefreshes.Attempt): CompanionEndpoint? {
        val remote = sharing.primaryConnection(attempt) ?: return null
        val peer = CompanionEndpoint(remote)
        if (!runCatching { remote.binder.linkToDeath(peer, 0) }.isSuccess) {
            remote.close()
            return null
        }
        val active = peer.isActive()
        val installed = synchronized(lock) {
            if (!active || !remote.isOpen()) return@synchronized false
            currentPeer = peer
            true
        }
        if (!installed) {
            remote.close()
            peer.unlink()
        }
        return peer.takeIf { installed }
    }

    override suspend fun offer(tun: ParcelFileDescriptor, token: String) {
        val peer = checkNotNull(peerWithBackhaul()) { "Companion VPN session is disconnected" }
        synchronized(lock) {
            check(currentPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime())) {
                "Companion VPN backhaul is unavailable"
            }
            lease.publish("${peer.nonce}/$token") { ParcelFileDescriptor.dup(tun.fileDescriptor) }
        }
    }

    override suspend fun withdraw() {
        synchronized(lock) { lease.clear() }
    }

    override fun isReady(): Boolean = peerWithBackhaul() != null

    private fun peerWithBackhaul(): CompanionEndpoint? {
        val peer = activePeer() ?: return null
        return synchronized(lock) {
            peer.takeIf { currentPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime()) }
        }
    }

    private fun CompanionEndpoint.hasBackhaul(now: Long): Boolean =
        remoteCoreTun != CORE_STOPPED && remote.matchesVpnIntent(true) &&
            backhaulRetry?.let { it.connectionId == connectionId && now < it.deadline } != true

    override fun forwarderAttached(): Boolean {
        val peer = peerWithBackhaul() ?: return false
        return synchronized(lock) {
            val offered = lease.token ?: return@synchronized false
            currentPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime()) && peer.remoteCoreTun == offered
        }
    }

    override fun forwarderAttachFailed() {
        synchronized(lock) {
            lease.clear()
            currentPeer?.let {
                backhaulRetry = BackhaulRetry(it.connectionId, SystemClock.elapsedRealtime() + FORWARDER_RETRY_MS)
            }
        }
    }

    private fun activePeer(): CompanionEndpoint? {
        val peer = synchronized(lock) { currentPeer } ?: return null
        if (!peer.isActive()) {
            dropPeer(peer)
            return null
        }
        return synchronized(lock) { peer.takeIf { currentPeer === it } }
    }

    private fun dropPeer(peer: CompanionEndpoint) {
        synchronized(lock) {
            if (currentPeer !== peer) return
            currentPeer = null
            lease.clear()
            peer.remote.close()
        }
        peer.unlink()
    }

    private inner class CompanionEndpoint(
        val remote: PrimaryPreferenceSync.Connection,
    ) : ICompanionEndpoint.Stub(), IBinder.DeathRecipient {
        val connectionId: String get() = remote.grant.token
        val nonce: String get() = remote.nonce

        var remoteCoreTun = CORE_STOPPED
            private set

        override fun binderDied() = dropPeer(this)
        fun unlink() { remote.binder.unlinkToDeath(this, 0) }

        fun isActive(): Boolean =
            remote.isOpen() && withLocalStatusIdentity {
                profileConnectionActive(connectionId) { sharing.connectionId() }
            }

        fun accept(reply: PrimarySyncReply): Boolean =
            remote.acceptSync(reply) {
                remoteCoreTun = reply.coreTun
                if (reply.coreTun == CORE_STOPPED || !reply.preferences.vpnWanted) lease.clear()
            }

        override fun isActive(challenge: String): Boolean =
            challenge == nonce && authorizedCaller() && synchronized(lock) { currentPeer === this }

        override fun take(token: Array<String?>): ParcelFileDescriptor? {
            if (token.size != 1 || !authorizedCaller()) return null
            return synchronized(lock) {
                if (currentPeer !== this || !hasBackhaul(SystemClock.elapsedRealtime())) return@synchronized null
                val copy = lease.copy { ParcelFileDescriptor.dup(it.fileDescriptor) } ?: return@synchronized null
                token[0] = copy.token
                copy.descriptor
            }
        }

        override fun resolve(
            protocol: Int,
            source: ByteArray,
            sourcePort: Int,
            target: ByteArray,
            targetPort: Int,
        ): String? {
            if (!authorizedCaller() || protocol !in SUPPORTED_PROTOCOLS ||
                sourcePort !in 0..65535 || targetPort !in 0..65535 ||
                source.size !in ADDRESS_SIZES || target.size !in ADDRESS_SIZES
            ) return null
            return withLocalStatusIdentity {
                val lookup = synchronized(lock) {
                    if (currentPeer !== this || !hasBackhaul(SystemClock.elapsedRealtime())) {
                        return@synchronized null
                    }
                    runCatching { lease.ownerLookup() }.getOrNull()
                } ?: return@withLocalStatusIdentity null
                val answer = runCatching {
                    lookup.resolve(
                        protocol,
                        InetSocketAddress(InetAddress.getByAddress(source), sourcePort),
                        InetSocketAddress(InetAddress.getByAddress(target), targetPort),
                    )
                }.getOrNull()
                answer?.takeIf {
                    activePeer() === this && synchronized(lock) {
                        currentPeer === this && lease.ownsLookup(lookup) &&
                            hasBackhaul(SystemClock.elapsedRealtime())
                    }
                }
            }
        }

        private fun authorizedCaller(): Boolean {
            if (!matchesStatusPeer(access.uid, Binder.getCallingUid(), remote.grant.userId)) return false
            if (isActive()) return true
            dropPeer(this)
            return false
        }
    }

    private data class BackhaulRetry(val connectionId: String, val deadline: Long)
}

/** Each publication owns its descriptor and optional owner lookup. Lock access at the call site. */
internal class PublishedTun<T : Closeable, L : Any>(
    private val openOwnerLookup: () -> L,
    private val closeOwnerLookup: (L) -> Unit,
) {
    data class Offer<T>(val descriptor: T, val token: String)

    private class Publication<T, L>(val offer: Offer<T>, val lookup: Lazy<L>)

    private var current: Publication<T, L>? = null
    val token get() = current?.offer?.token

    fun publish(token: String, duplicate: () -> T) {
        if (this.token == token) return
        val next = Publication(Offer(duplicate(), token), lazy(LazyThreadSafetyMode.NONE, openOwnerLookup))
        clear()
        current = next
    }

    fun copy(duplicate: (T) -> T): Offer<T>? =
        current?.offer?.let { Offer(duplicate(it.descriptor), it.token) }

    fun ownerLookup(): L? = current?.lookup?.value

    fun ownsLookup(lookup: L): Boolean =
        current?.lookup?.let { it.isInitialized() && it.value === lookup } == true

    fun clear() {
        val publication = current ?: return
        current = null
        closeTunDescriptor(publication.offer.descriptor)
        if (publication.lookup.isInitialized()) closeOwnerLookup(publication.lookup.value)
    }
}

private const val TAG = "ProfileConnection"
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
