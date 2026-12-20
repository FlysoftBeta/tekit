package app.tekit.sharing

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import app.tekit.protocol.Endpoints
import app.tekit.vpn.CompanionTunLease
import app.tekit.vpn.ConnectionOwners
import app.tekit.vpn.VpnBackhaul
import app.tekit.vpn.VpnProcessMode
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Process-local entry point for the live Primary and Companion connection. */
internal object ProfileConnection {
    @Volatile
    private var session: ProfileSession? = null
    private val connected = MutableStateFlow(false)
    /** Primary observes its peer. Companion gets connection status from its live preferences. */
    val companionConnected: StateFlow<Boolean> = connected.asStateFlow()

    @Synchronized
    fun install(
        context: Context,
        mode: VpnProcessMode,
        managedProfileUser: () -> Int?,
        hasLocalAuthority: () -> Boolean,
    ) {
        require(mode != VpnProcessMode.DISABLED)
        check(session == null)
        val current = ProfileSession(
            context.applicationContext, mode, connected, managedProfileUser, hasLocalAuthority,
        )
        if (!current.validLocalProfile()) return
        VpnProcessMode.install(mode, current)
        session = current
        current.monitor()
    }

    /** Serves an authorized Primary bridge call under the Companion's original Binder identity. */
    fun coreTunStatus(connectionId: String, nonce: String, companion: IBinder): String? =
        session?.takeIf { it.mode == VpnProcessMode.CORE }?.coreTunStatus(connectionId, nonce, companion)
}

private class ProfileSession(
    private val context: Context,
    val mode: VpnProcessMode,
    private val companionConnected: MutableStateFlow<Boolean>,
    private val managedProfileUser: () -> Int?,
    private val hasLocalAuthority: () -> Boolean,
) : VpnBackhaul {
    private val userManager = context.getSystemService(UserManager::class.java)
    private val access = ProfileStatusAccess(context)
    private val primarySharing by lazy { PrimaryStatusSharing(context) }
    private val companionSharing by lazy { CompanionStatusSharing(context) }

    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val lease = PublishedTun<ParcelFileDescriptor>()
    private val owners by lazy { ConnectionOwners(context) }
    private var primaryPeer: PrimaryPeer? = null
    private var companionPeer: CompanionEndpoint? = null
    private var primaryAttempt = 0L
    private var backhaulRetry: BackhaulRetry? = null

    @Volatile
    private var coreTun = CORE_STOPPED

    override fun reportCoreTun(ready: Boolean, token: String?) {
        coreTun = if (ready) token ?: CORE_READY else CORE_STOPPED
    }

    fun validLocalProfile(): Boolean = runCatching {
        val manager = userManager ?: return false
        if (!access.ownsAppUid()) return false
        when (mode) {
            VpnProcessMode.CORE -> access.userId != Endpoints.USER_ID &&
                UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE) in manager.userProfiles &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || manager.isManagedProfile)
            VpnProcessMode.FORWARDER ->
                access.userId == Endpoints.USER_ID && (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !manager.isManagedProfile)
            VpnProcessMode.DISABLED -> false
        }
    }.getOrDefault(false)

    fun monitor() {
        worker.launch {
            var refresh: Job? = null
            while (true) {
                if (mode == VpnProcessMode.CORE) {
                    val peer = currentPrimaryPeer()
                    if (peer != null && !peer.companionIsActive()) dropPrimaryPeer(peer)
                } else {
                    currentCompanionPeer()
                    if (refresh?.isActive != true) {
                        refresh = worker.launch { refreshCompanion() }
                    }
                }
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun refreshCompanion() {
        val peer = currentCompanionPeer() ?: openCompanionPeer() ?: return
        val reply = peer.remote.sync(peer.nonce, peer)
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
        val user = runCatching { managedProfileUser() }.getOrNull() ?: return null
        if (user == Endpoints.USER_ID || !validStatusUser(user)) return null
        val remote = companionSharing.primaryConnection() ?: return null
        if (remote.grant.userId != user) {
            remote.close()
            return null
        }
        val peer = CompanionEndpoint(remote)
        if (!runCatching { remote.binder.linkToDeath(peer, 0) }.isSuccess) {
            remote.close()
            return null
        }
        val active = peer.isActive()
        val installed = synchronized(lock) {
            if (!active || !remote.isOpen() || !remote.binder.isBinderAlive || !peer.fresh(SystemClock.elapsedRealtime())) {
                return@synchronized false
            }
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
        profileConnectionActive(connectionId, hasLocalAuthority) {
            if (mode == VpnProcessMode.CORE) primarySharing.connectionId() else companionSharing.connectionId()
        }
    }

    fun coreTunStatus(connectionId: String, nonce: String, remote: IBinder): String? {
        if (!matchesStatusPeer(access.uid, Binder.getCallingUid(), Endpoints.USER_ID) ||
            !validNonce(nonce) || !isConnectionActive(connectionId)
        ) return null

        val (existing, attempt) = synchronized(lock) {
            val matching = primaryPeer?.takeIf {
                it.connectionId == connectionId && it.nonce == nonce && it.binder === remote
            }
            matching to if (matching == null) ++primaryAttempt else primaryAttempt
        }
        val peer = existing ?: bindPrimaryPeer(connectionId, nonce, remote, attempt) ?: return null
        if (existing != null && !peer.companionIsActive()) {
            dropPrimaryPeer(peer)
            return null
        }
        if (currentPrimaryPeer() !== peer) return null
        val tun = coreTun
        return if (tun == CORE_STOPPED || tun.startsWith("$nonce/")) tun else CORE_READY
    }

    private fun bindPrimaryPeer(connectionId: String, nonce: String, remote: IBinder, attempt: Long): PrimaryPeer? {
        val endpoint = ICompanionVpnEndpoint.Stub.asInterface(remote) ?: return null
        val peer = PrimaryPeer(endpoint, connectionId, nonce)
        val started = SystemClock.elapsedRealtime()
        if (!peer.companionIsActive() || !runCatching { remote.linkToDeath(peer, 0) }.isSuccess) return null
        val active = isConnectionActive(connectionId)
        var previous: PrimaryPeer? = null
        val installed = synchronized(lock) {
            if (!active || attempt != primaryAttempt || !remote.isBinderAlive ||
                !profileResponseFresh(started, SystemClock.elapsedRealtime())
            ) return@synchronized false
            previous = primaryPeer
            primaryPeer = peer
            companionConnected.value = true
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
        remoteCoreTun != CORE_STOPPED && remote.matchesVpnIntent(true) && fresh(now) &&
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
        if (!peer.binder.isBinderAlive || !isConnectionActive(peer.connectionId)) {
            dropPrimaryPeer(peer)
            return null
        }
        return synchronized(lock) { peer.takeIf { primaryPeer === it } }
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
            primaryPeer = null
            companionConnected.value = false
        }
        peer.unlink()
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
        val endpoint: ICompanionVpnEndpoint,
        val connectionId: String,
        val nonce: String,
    ) : IBinder.DeathRecipient {
        val binder: IBinder get() = endpoint.asBinder()
        override fun binderDied() = dropPrimaryPeer(this)
        fun unlink() { binder.unlinkToDeath(this, 0) }

        fun companionIsActive(): Boolean =
            runCatching { withLocalStatusIdentity { endpoint.isActive(nonce) } }.getOrDefault(false)
    }

    private inner class CompanionEndpoint(
        val remote: PrimaryPreferenceSync.Connection,
    ) : ICompanionVpnEndpoint.Stub(), IBinder.DeathRecipient {
        val connectionId: String get() = remote.grant.token
        val nonce: String = UUID.randomUUID().toString()

        var remoteCoreTun = CORE_STOPPED
            private set
        @Volatile
        private var lastResponseAt = SystemClock.elapsedRealtime()

        override fun binderDied() = dropCompanionPeer(this)
        fun unlink() { remote.binder.unlinkToDeath(this, 0) }

        fun fresh(now: Long): Boolean = profileResponseFresh(lastResponseAt, now)

        fun isActive(): Boolean =
            remote.isOpen() && remote.binder.isBinderAlive && fresh(SystemClock.elapsedRealtime()) &&
                isConnectionActive(connectionId)

        fun accept(reply: PrimarySyncReply): Boolean =
            remote.acceptSync(reply, lastResponseAt, SystemClock::elapsedRealtime) { acceptedAt ->
                remoteCoreTun = reply.coreTun
                lastResponseAt = acceptedAt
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
            val published = synchronized(lock) {
                companionPeer === this && hasBackhaul(SystemClock.elapsedRealtime()) && lease.isPublished
            }
            if (!published) return null
            val answer = withLocalStatusIdentity {
                runCatching {
                    owners.resolve(
                        protocol,
                        InetSocketAddress(InetAddress.getByAddress(source), sourcePort),
                        InetSocketAddress(InetAddress.getByAddress(target), targetPort),
                    )
                }.getOrNull()
            }
            return answer?.takeIf { currentCompanionPeer() === this }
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
    hasLocalAuthority: () -> Boolean,
    activeConnectionId: () -> String?,
): Boolean = runCatching { hasLocalAuthority() && activeConnectionId() == connectionId }.getOrDefault(false)

/** Each publication owns one duplicate. Every reader owns its own copy. */
internal class PublishedTun<T : Closeable> {
    data class Offer<T>(val descriptor: T, val token: String)

    private var current: Offer<T>? = null
    val isPublished get() = current != null
    val token get() = current?.token

    fun publish(token: String, duplicate: () -> T) {
        if (current?.token == token) return
        val next = Offer(duplicate(), token)
        clear()
        current = next
    }

    fun copy(duplicate: (T) -> T): Offer<T>? =
        current?.let { Offer(duplicate(it.descriptor), it.token) }

    fun clear() {
        current?.descriptor?.let(::closeTunDescriptor)
        current = null
    }
}

private fun closeTunDescriptor(descriptor: Closeable) {
    runCatching { descriptor.close() }
}

internal fun profileResponseFresh(lastResponseAt: Long, now: Long): Boolean =
    now - lastResponseAt < SESSION_TIMEOUT_MS

internal const val CORE_STOPPED = "stopped"
internal const val CORE_READY = "ready"
private const val REFRESH_INTERVAL_MS = 2_000L
private const val SESSION_TIMEOUT_MS = 6_000L
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
