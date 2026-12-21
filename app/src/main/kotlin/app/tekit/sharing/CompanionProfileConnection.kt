package app.tekit.sharing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import app.tekit.vpn.ConnectionOwners
import app.tekit.vpn.ForwarderAttachmentWindow
import app.tekit.vpn.ForwarderBackhaul
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Synchronizes Companion with Primary and publishes the Main User TUN. */
internal class CompanionProfileConnection(
    private val context: Context,
    private val access: ProfileStatusAccess,
    private val sharing: CompanionStatusSharing,
) : ForwarderBackhaul {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun acceptGrant(intent: Intent, caller: ComponentName?): StatusGrantAcceptance =
        sharing.acceptGrant(intent, caller) { CompanionEndpoint(it) }

    fun onManagementLost() = sharing.onManagementLost(worker)

    fun monitor() {
        worker.launch {
            val refreshes = CompanionRefreshes(worker, sharing::currentConnection, SystemClock::elapsedRealtime)
            monitorCompanionProfile(sharing.grantRefreshes(), refreshes, ::refreshPeer)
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
        remote.sync()
    }

    override suspend fun offer(tun: ParcelFileDescriptor, token: String): Boolean {
        val peer = checkNotNull(activePeer()) { "Companion VPN session is disconnected" }
        return peer.offer(tun, token)
    }

    override suspend fun withdraw(token: String) {
        sharing.currentConnection()?.endpoint?.withdraw(token)
    }

    override fun isReady(): Boolean = activePeer()?.isReady() == true

    override fun forwarderAttached(): Boolean = activePeer()?.forwarderAttached() == true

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

        private fun <T> withBackhaul(use: (Long) -> T): T? = remote.withVpnIntent(true) { now ->
            if (remoteCoreTun != CORE_STOPPED && lease.canOffer(now)) use(now) else null
        }

        override suspend fun offer(tun: ParcelFileDescriptor, token: String): Boolean {
            val offered = withBackhaul { now ->
                lease.offer("${remote.nonce}/$token", remoteCoreTun, now) {
                    ParcelFileDescriptor.dup(tun.fileDescriptor)
                }
            }
            checkNotNull(offered) { "Companion VPN backhaul is unavailable" }
            offered.withdrawn?.close()
            return offered.accepted
        }

        override suspend fun withdraw(token: String) {
            remote.withOpen { lease.withdraw("${remote.nonce}/$token") }?.close()
        }

        override fun forwarderAttached(): Boolean = withBackhaul { lease.token == remoteCoreTun } == true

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
            token: String?,
            protocol: Int,
            source: ByteArray,
            sourcePort: Int,
            target: ByteArray,
            targetPort: Int,
        ): String? {
            if (token == null || !authorizedCaller() || protocol !in SUPPORTED_PROTOCOLS ||
                sourcePort !in 0..65535 || targetPort !in 0..65535 ||
                source.size !in ADDRESS_SIZES || target.size !in ADDRESS_SIZES
            ) return null
            return withLocalStatusIdentity {
                val publication = withBackhaul { lease.publicationFor(token) } ?: return@withLocalStatusIdentity null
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
                    remote.hasOpenGrant() && withBackhaul { lease.publicationFor(token) === publication } == true
                }
            }
        }

        private fun authorizedCaller(): Boolean =
            matchesStatusPeer(access.uid, Binder.getCallingUid(), remote.grant.userId) && remote.hasOpenGrant()
    }
}

internal suspend fun monitorCompanionProfile(
    grants: Flow<Boolean>,
    refreshes: CompanionRefreshes,
    refresh: suspend (CompanionRefreshes.Attempt) -> Unit,
) {
    grants.collectLatest { present ->
        while (refreshes.tick(present, refresh)) delay(PROFILE_REFRESH_INTERVAL_MS)
    }
}

/** Detaching a publication transfers cleanup to the caller. Guard selection and copying at the call site. */
internal class PublishedTun<T : Closeable, L : Any>(
    private val openOwnerLookup: () -> L,
    private val closeOwnerLookup: (L) -> Unit,
) {
    data class Offer<T>(val descriptor: T, val token: String)
    data class OfferResult(val accepted: Boolean, val withdrawn: Closeable?)

    class Publication<T : Closeable, L : Any>(
        val offer: Offer<T>,
        startedAt: Long,
        openOwnerLookup: () -> L,
        private val closeOwnerLookup: (L) -> Unit,
    ) : Closeable {
        private val attachment = ForwarderAttachmentWindow(startedAt)
        private var closed = false
        private val lookup = lazy(LazyThreadSafetyMode.NONE, openOwnerLookup)

        fun attachmentExpired(now: Long, mountedToken: String): Boolean =
            attachment.expired(now, attached = mountedToken == offer.token)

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
    private var retryAfter = 0L

    fun canOffer(now: Long): Boolean = now >= retryAfter

    fun offer(token: String, mountedToken: String, now: Long, duplicate: () -> T): OfferResult {
        val current = publication
        if (current != null && current.offer.token == token) {
            if (!current.attachmentExpired(now, mountedToken)) return OfferResult(true, null)
            retryAfter = now + FORWARDER_RETRY_MS
            return OfferResult(false, withdraw())
        }
        publication = Publication(Offer(duplicate(), token), now, openOwnerLookup, closeOwnerLookup)
        return OfferResult(true, current)
    }

    fun copy(duplicate: (T) -> T): Offer<T>? =
        publication?.offer?.let { Offer(duplicate(it.descriptor), it.token) }

    fun publicationFor(token: String): Publication<T, L>? = publication?.takeIf { it.offer.token == token }

    fun withdraw(token: String): Publication<T, L>? = publicationFor(token)?.let { withdraw() }

    fun withdraw(): Publication<T, L>? = publication.also { publication = null }
}

private const val TAG = "ProfileConnection"
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
