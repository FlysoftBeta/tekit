package app.tekit.sharing

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import app.tekit.RuntimeRole
import app.tekit.protocol.Endpoints
import app.tekit.vpn.CompanionTunLease
import app.tekit.vpn.ConnectionOwners
import app.tekit.vpn.VpnBackhaul
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Process-local entry point for the live Primary and Companion connection. */
internal object ProfileConnection {
    @Volatile
    private var session: ProfileSession? = null
    private val mutableCompanionSessionId = MutableStateFlow<Long?>(null)
    /** Identifies the live Companion peer in Primary, or null while disconnected. */
    val companionSessionId: StateFlow<Long?> = mutableCompanionSessionId.asStateFlow()

    @Synchronized
    fun install(context: Context, role: RuntimeRole): VpnBackhaul? {
        if (role == RuntimeRole.UNSUPPORTED) return null
        check(session == null)
        val current = ProfileSession(context.applicationContext, role, mutableCompanionSessionId)
        if (!current.validLocalProfile()) return null
        session = current
        current.monitor()
        return current
    }

    /** Serves an authorized Primary bridge call under the Companion's original Binder identity. */
    fun coreTunStatus(connectionId: String, nonce: String, companion: ICompanionEndpoint): String? =
        session?.takeIf { it.role == RuntimeRole.PRIMARY }?.coreTunStatus(connectionId, nonce, companion)

    fun hasActiveCompanion(connectionId: String, nonce: String): Boolean =
        session?.takeIf { it.role == RuntimeRole.PRIMARY }?.hasActiveCompanion(connectionId, nonce) == true
}

private class ProfileSession(
    private val context: Context,
    val role: RuntimeRole,
    private val companionSessionId: MutableStateFlow<Long?>,
) : VpnBackhaul {
    private val userManager = context.getSystemService(UserManager::class.java)
    private val access = ProfileStatusAccess(context)
    private val primarySharing by lazy { PrimaryStatusSharing(context) }
    private val companionSharing by lazy { CompanionStatusSharing(context) }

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
    private var primaryPeer: PrimaryPeer? = null
    private var companionPeer: CompanionEndpoint? = null
    private var primaryAttempt = 0L
    private var lastBoundPrimaryAttempt = 0L
    private var backhaulRetry: BackhaulRetry? = null

    @Volatile
    private var coreTun = CORE_STOPPED

    override fun reportCoreTun(ready: Boolean, token: String?) {
        coreTun = if (ready) token ?: CORE_READY else CORE_STOPPED
    }

    fun validLocalProfile(): Boolean = runCatching {
        val manager = userManager ?: return false
        if (!access.ownsAppUid()) return false
        when (role) {
            RuntimeRole.PRIMARY -> access.userId != Endpoints.USER_ID &&
                UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE) in manager.userProfiles &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || manager.isManagedProfile)
            RuntimeRole.COMPANION ->
                access.userId == Endpoints.USER_ID && (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !manager.isManagedProfile)
            RuntimeRole.UNSUPPORTED -> false
        }
    }.getOrDefault(false)

    fun monitor() {
        worker.launch {
            if (role == RuntimeRole.PRIMARY) {
                while (true) {
                    currentPrimaryPeer()
                    delay(REFRESH_INTERVAL_MS)
                }
            } else {
                val refreshes = CompanionRefreshes(worker)
                companionSharing.savedGrantPresence().collectLatest { present ->
                    currentCompanionPeer()
                    if (!present) return@collectLatest
                    while (true) {
                        refreshes.tick { bind -> refreshCompanion(bind) }
                        delay(REFRESH_INTERVAL_MS)
                        currentCompanionPeer()
                    }
                }
            }
        }
    }

    private fun refreshCompanion(bind: (PrimaryPreferenceSync.Connection) -> Unit) {
        val peer = currentCompanionPeer() ?: openCompanionPeer() ?: return
        bind(peer.remote)
        val reply = peer.remote.sync(peer)
        if (reply == null || !peer.isActive()) {
            dropCompanionPeer(peer)
            return
        }
        val applied = synchronized(lock) {
            companionPeer === peer && peer.accept(reply)
        }
        if (!applied) dropCompanionPeer(peer)
    }

    private fun openCompanionPeer(): CompanionEndpoint? {
        val remote = companionSharing.primaryConnection() ?: return null
        val peer = CompanionEndpoint(remote)
        if (!runCatching { remote.binder.linkToDeath(peer, 0) }.isSuccess) {
            remote.close()
            return null
        }
        val active = peer.isActive()
        val installed = synchronized(lock) {
            if (!active || !remote.isOpen()) return@synchronized false
            companionPeer = peer
            true
        }
        if (!installed) {
            remote.close()
            peer.unlink()
        }
        return peer.takeIf { installed }
    }

    private fun isConnectionActive(connectionId: String): Boolean = withLocalStatusIdentity {
        profileConnectionActive(connectionId) {
            if (role == RuntimeRole.PRIMARY) primarySharing.connectionId() else companionSharing.connectionId()
        }
    }

    fun coreTunStatus(connectionId: String, nonce: String, companion: ICompanionEndpoint): String? {
        if (!matchesStatusPeer(access.uid, Binder.getCallingUid(), Endpoints.USER_ID) ||
            !validNonce(nonce) || !isConnectionActive(connectionId)
        ) return null

        val binder = companion.asBinder()
        val (existing, attempt) = synchronized(lock) {
            val matching = primaryPeer?.takeIf {
                it.connectionId == connectionId && it.nonce == nonce && it.binder === binder
            }
            matching to if (matching == null) ++primaryAttempt else primaryAttempt
        }
        val peer = existing ?: bindPrimaryPeer(connectionId, nonce, companion, attempt) ?: return null
        if (existing != null && !peer.companionIsActive()) {
            dropPrimaryPeer(peer)
            return null
        }
        if (!validatePrimaryPeer(peer, refresh = existing != null)) return null
        val tun = coreTun
        return if (tun == CORE_STOPPED || tun.startsWith("$nonce/")) tun else CORE_READY
    }

    fun hasActiveCompanion(connectionId: String, nonce: String): Boolean {
        val peer = currentPrimaryPeer()?.takeIf { it.connectionId == connectionId && it.nonce == nonce }
            ?: return false
        if (!peer.companionIsActive()) {
            dropPrimaryPeer(peer)
            return false
        }
        return currentPrimaryPeer() === peer
    }

    private fun bindPrimaryPeer(
        connectionId: String,
        nonce: String,
        companion: ICompanionEndpoint,
        attempt: Long,
    ): PrimaryPeer? {
        val peer = PrimaryPeer(companion, connectionId, nonce)
        if (!peer.companionIsActive() || !runCatching { peer.binder.linkToDeath(peer, 0) }.isSuccess) return null
        val active = isConnectionActive(connectionId)
        var previous: PrimaryPeer? = null
        val installed = synchronized(lock) {
            if (!active || attempt <= lastBoundPrimaryAttempt || !peer.binder.isBinderAlive ||
                !peer.deadline.refresh(SystemClock.elapsedRealtime())
            ) return@synchronized false
            previous = primaryPeer
            primaryPeer = peer
            lastBoundPrimaryAttempt = attempt
            companionSessionId.value = attempt
            true
        }
        if (!installed) {
            peer.unlink()
            return null
        }
        previous?.unlink()
        return peer
    }

    override suspend fun offer(tun: ParcelFileDescriptor, token: String) {
        val peer = checkNotNull(availableCompanionPeer()) { "Companion VPN session is disconnected" }
        synchronized(lock) {
            check(companionPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime())) {
                "Companion VPN backhaul is unavailable"
            }
            lease.publish("${peer.nonce}/$token") { ParcelFileDescriptor.dup(tun.fileDescriptor) }
        }
    }

    override fun take(): CompanionTunLease? {
        val peer = currentPrimaryPeer() ?: return null
        val token = arrayOfNulls<String>(1)
        val fd = runCatching { peer.endpoint.take(token) }.getOrElse {
            dropPrimaryPeer(peer)
            return null
        } ?: return null
        val tag = token[0]
        if (tag == null || !tag.startsWith("${peer.nonce}/") || currentPrimaryPeer() !== peer) {
            closeTunDescriptor(fd)
            return null
        }
        return CompanionTunLease(fd, tag)
    }

    override suspend fun withdraw() {
        synchronized(lock) { lease.clear() }
    }

    override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? {
        val peer = currentPrimaryPeer() ?: return null
        val sourceBytes = source.address?.address ?: return null
        val targetBytes = target.address?.address ?: return null
        val answer = runCatching {
            peer.endpoint.resolve(protocol, sourceBytes, source.port, targetBytes, target.port)
        }.getOrElse {
            dropPrimaryPeer(peer)
            return null
        }
        return answer?.takeIf { currentPrimaryPeer() === peer }
    }

    override fun isReady(): Boolean = availableCompanionPeer() != null

    private fun availableCompanionPeer(): CompanionEndpoint? {
        val peer = currentCompanionPeer() ?: return null
        return synchronized(lock) {
            peer.takeIf { companionPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime()) }
        }
    }

    private fun CompanionEndpoint.hasBackhaul(now: Long): Boolean =
        remoteCoreTun != CORE_STOPPED && remote.matchesVpnIntent(true) &&
            backhaulRetry?.let { it.connectionId == connectionId && now < it.deadline } != true

    override fun forwarderAttached(): Boolean {
        val peer = availableCompanionPeer() ?: return false
        return synchronized(lock) {
            val offered = lease.token ?: return@synchronized false
            companionPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime()) && peer.remoteCoreTun == offered
        }
    }

    override fun forwarderAttachFailed() {
        synchronized(lock) {
            lease.clear()
            companionPeer?.let {
                backhaulRetry = BackhaulRetry(it.connectionId, SystemClock.elapsedRealtime() + FORWARDER_RETRY_MS)
            }
        }
    }

    private fun currentPrimaryPeer(): PrimaryPeer? {
        val peer = synchronized(lock) { primaryPeer } ?: return null
        return peer.takeIf { validatePrimaryPeer(it) }
    }

    private fun validatePrimaryPeer(peer: PrimaryPeer, refresh: Boolean = false): Boolean {
        val active = peer.binder.isBinderAlive && isConnectionActive(peer.connectionId)
        synchronized(lock) {
            if (primaryPeer !== peer) return false
            val now = SystemClock.elapsedRealtime()
            if (active && (if (refresh) peer.deadline.refresh(now) else peer.deadline.isFresh(now))) return true
            clearPrimaryPeer()
        }
        peer.unlink()
        return false
    }

    private fun currentCompanionPeer(): CompanionEndpoint? {
        val peer = synchronized(lock) { companionPeer } ?: return null
        if (!peer.isActive()) {
            dropCompanionPeer(peer)
            return null
        }
        return synchronized(lock) { peer.takeIf { companionPeer === it } }
    }

    private fun dropPrimaryPeer(peer: PrimaryPeer) {
        synchronized(lock) {
            if (primaryPeer !== peer) return
            clearPrimaryPeer()
        }
        peer.unlink()
    }

    private fun clearPrimaryPeer() {
        primaryPeer = null
        companionSessionId.value = null
    }

    private fun dropCompanionPeer(peer: CompanionEndpoint) {
        synchronized(lock) {
            if (companionPeer !== peer) return
            companionPeer = null
            lease.clear()
            peer.remote.close()
        }
        peer.unlink()
    }

    private inner class PrimaryPeer(
        val endpoint: ICompanionEndpoint,
        val connectionId: String,
        val nonce: String,
    ) : IBinder.DeathRecipient {
        val binder: IBinder get() = endpoint.asBinder()
        val deadline = ProfileSyncDeadline(SystemClock.elapsedRealtime())
        override fun binderDied() = dropPrimaryPeer(this)
        fun unlink() { binder.unlinkToDeath(this, 0) }

        fun companionIsActive(): Boolean =
            runCatching { withLocalStatusIdentity { endpoint.isActive(nonce) } }.getOrDefault(false)
    }

    private inner class CompanionEndpoint(
        val remote: PrimaryPreferenceSync.Connection,
    ) : ICompanionEndpoint.Stub(), IBinder.DeathRecipient {
        val connectionId: String get() = remote.grant.token
        val nonce: String get() = remote.nonce

        var remoteCoreTun = CORE_STOPPED
            private set

        override fun binderDied() = dropCompanionPeer(this)
        fun unlink() { remote.binder.unlinkToDeath(this, 0) }

        fun isActive(): Boolean =
            remote.isOpen() && isConnectionActive(connectionId)

        fun accept(reply: PrimarySyncReply): Boolean =
            remote.acceptSync(reply) {
                remoteCoreTun = reply.coreTun
                if (reply.coreTun == CORE_STOPPED || !reply.preferences.vpnWanted) lease.clear()
            }

        override fun isActive(challenge: String): Boolean =
            challenge == nonce && authorizedCaller() && synchronized(lock) { companionPeer === this }

        override fun take(token: Array<String?>): ParcelFileDescriptor? {
            if (token.size != 1 || !authorizedCaller()) return null
            return synchronized(lock) {
                if (companionPeer !== this || !hasBackhaul(SystemClock.elapsedRealtime())) return@synchronized null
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
                    if (companionPeer !== this || !hasBackhaul(SystemClock.elapsedRealtime())) {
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
                    currentCompanionPeer() === this && synchronized(lock) {
                        companionPeer === this && lease.ownsLookup(lookup) &&
                            hasBackhaul(SystemClock.elapsedRealtime())
                    }
                }
            }
        }

        private fun authorizedCaller(): Boolean {
            if (!matchesStatusPeer(access.uid, Binder.getCallingUid(), remote.grant.userId)) return false
            if (isActive()) return true
            dropCompanionPeer(this)
            return false
        }
    }

    private data class BackhaulRetry(val connectionId: String, val deadline: Long)
}

private fun validNonce(value: String): Boolean =
    value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal inline fun profileConnectionActive(
    connectionId: String,
    authorizedConnectionId: () -> String?,
): Boolean = runCatching { authorizedConnectionId() == connectionId }.getOrDefault(false)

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

private fun closeTunDescriptor(descriptor: Closeable) {
    runCatching { descriptor.close() }
}

internal fun profileResponseFresh(lastResponseAt: Long, now: Long): Boolean =
    now - lastResponseAt < SESSION_TIMEOUT_MS

/** A missed sync expires the peer even when the Binder remains alive. Lock at the call site. */
internal class ProfileSyncDeadline(private var lastSyncAt: Long) {
    fun isFresh(now: Long): Boolean = profileResponseFresh(lastSyncAt, now)

    fun refresh(now: Long): Boolean {
        if (!isFresh(now)) return false
        lastSyncAt = now
        return true
    }
}

internal const val CORE_STOPPED = "stopped"
internal const val CORE_READY = "ready"
private const val TAG = "ProfileConnection"
private const val REFRESH_INTERVAL_MS = 2_000L
private const val SESSION_TIMEOUT_MS = 6_000L
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
