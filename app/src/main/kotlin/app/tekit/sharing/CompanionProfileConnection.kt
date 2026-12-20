package app.tekit.sharing

import android.content.Context
import android.os.Binder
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
    private val context: Context,
    private val access: ProfileStatusAccess,
    private val sharing: CompanionStatusSharing,
) : ForwarderBackhaul {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // All accesses occur while operating on the selected connection.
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
        val existing = sharing.currentConnection()
        val remote = if (existing == null) {
            sharing.openPrimaryConnection(attempt) { CompanionEndpoint(it) } ?: return
        } else {
            if (!attempt.tryBind(existing)) return
            existing
        }
        if (!remote.hasOpenGrant()) return
        val reply = remote.sync()
        if (reply == null) {
            remote.close()
            return
        }
        if (remote.hasOpenGrant()) remote.acceptSync(reply)
    }

    override suspend fun offer(tun: ParcelFileDescriptor, token: String) {
        val peer = checkNotNull(activePeer()) { "Companion VPN session is disconnected" }
        peer.offer(tun, token)
    }

    override suspend fun withdraw() {
        sharing.currentConnection()?.endpoint?.withdraw()
    }

    override fun isReady(): Boolean = activePeer()?.isReady() == true

    override fun forwarderAttached(): Boolean = activePeer()?.forwarderAttached() == true

    override fun forwarderAttachFailed() {
        sharing.currentConnection()?.endpoint?.forwarderAttachFailed()
    }

    private fun activePeer(): PrimaryPreferenceSync.Endpoint? =
        sharing.currentConnection()?.takeIf { it.hasOpenGrant() }?.endpoint

    private inner class CompanionEndpoint(
        private val remote: PrimaryPreferenceSync.Connection,
    ) : ICompanionEndpoint.Stub(), PrimaryPreferenceSync.Endpoint {
        private val lease = PublishedTun<ParcelFileDescriptor, ConnectionOwners>(
            openOwnerLookup = { ConnectionOwners(context) },
            closeOwnerLookup = { lookup ->
                withLocalStatusIdentity {
                    runCatching { lookup.close() }
                        .onFailure { Log.w(TAG, "Could not unregister the Main User package observer", it) }
                }
            },
        )
        private var remoteCoreTun = CORE_STOPPED

        override val callback: ICompanionEndpoint get() = this

        override fun isActive(challenge: String): Boolean = challenge == remote.nonce && authorizedCaller()

        override fun take(token: Array<String?>): ParcelFileDescriptor? {
            if (token.size != 1 || !authorizedCaller()) return null
            return withBackhaul {
                val copy = lease.copy { ParcelFileDescriptor.dup(it.fileDescriptor) } ?: return@withBackhaul null
                token[0] = copy.token
                copy.descriptor
            }
        }

        override fun isReady(): Boolean = withBackhaul { true } == true

        private fun <T> withBackhaul(use: () -> T): T? = remote.withVpnIntent(true) { now ->
            val retrying = backhaulRetry?.let {
                it.grantToken == remote.grant.token && now < it.deadline
            } == true
            if (remoteCoreTun != CORE_STOPPED && !retrying) use() else null
        }

        override suspend fun offer(tun: ParcelFileDescriptor, token: String) {
            var previous: Closeable? = null
            val offered = withBackhaul {
                previous = lease.publish("${remote.nonce}/$token") { ParcelFileDescriptor.dup(tun.fileDescriptor) }
                true
            }
            check(offered == true) { "Companion VPN backhaul is unavailable" }
            previous?.close()
        }

        override suspend fun withdraw() {
            remote.withOpen { lease.withdraw() }?.close()
        }

        override fun forwarderAttached(): Boolean = withBackhaul { lease.token == remoteCoreTun } == true

        override fun forwarderAttachFailed() {
            remote.withOpen { now ->
                backhaulRetry = BackhaulRetry(remote.grant.token, now + FORWARDER_RETRY_MS)
                lease.withdraw()
            }?.close()
        }

        /** Updates the endpoint while applying a reply to the selected connection. */
        override fun applyCoreTun(reply: PrimarySyncReply): Closeable? {
            remoteCoreTun = reply.coreTun
            return if (reply.coreTun == CORE_STOPPED || !reply.preferences.vpnWanted) lease.withdraw() else null
        }

        /** The detached endpoint can no longer acquire or publish a lease. */
        override fun close() {
            lease.withdraw()?.close()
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
                val publication = withBackhaul { lease.publication } ?: return@withLocalStatusIdentity null
                val lookup = runCatching { publication.ownerLookup() }.getOrNull()
                    ?: return@withLocalStatusIdentity null
                val answer = runCatching {
                    lookup.resolve(
                        protocol,
                        InetSocketAddress(InetAddress.getByAddress(source), sourcePort),
                        InetSocketAddress(InetAddress.getByAddress(target), targetPort),
                    )
                }.getOrNull()
                answer?.takeIf {
                    remote.hasOpenGrant() && withBackhaul { lease.publication === publication } == true
                }
            }
        }

        private fun authorizedCaller(): Boolean =
            matchesStatusPeer(access.uid, Binder.getCallingUid(), remote.grant.userId) && remote.hasOpenGrant()
    }

    private data class BackhaulRetry(val grantToken: String, val deadline: Long)
}

/** Detaching a publication transfers cleanup to the caller. Guard selection and copying at the call site. */
internal class PublishedTun<T : Closeable, L : Any>(
    private val openOwnerLookup: () -> L,
    private val closeOwnerLookup: (L) -> Unit,
) {
    data class Offer<T>(val descriptor: T, val token: String)

    class Publication<T : Closeable, L : Any>(
        val offer: Offer<T>,
        openOwnerLookup: () -> L,
        private val closeOwnerLookup: (L) -> Unit,
    ) : Closeable {
        private var closed = false
        private val lookup = lazy(LazyThreadSafetyMode.NONE, openOwnerLookup)

        fun ownerLookup(): L? = synchronized(this) { if (closed) null else lookup.value }

        override fun close() {
            val opened = synchronized(this) {
                if (closed) return
                closed = true
                if (lookup.isInitialized()) lookup.value else null
            }
            closeTunDescriptor(offer.descriptor)
            opened?.let(closeOwnerLookup)
        }
    }

    var publication: Publication<T, L>? = null
        private set
    val token get() = publication?.offer?.token

    fun publish(token: String, duplicate: () -> T): Publication<T, L>? {
        if (this.token == token) return null
        val next = Publication(Offer(duplicate(), token), openOwnerLookup, closeOwnerLookup)
        return publication.also { publication = next }
    }

    fun copy(duplicate: (T) -> T): Offer<T>? =
        publication?.offer?.let { Offer(duplicate(it.descriptor), it.token) }

    fun withdraw(): Publication<T, L>? = publication.also { publication = null }
}

private const val TAG = "ProfileConnection"
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
