package app.tekit.vpn

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class CrossProfileVpnState { Disconnected, Connecting, Connected }

/** Process-local entry points for the Primary core and the Main User VPN. */
object CrossProfileVpnSession {
    @Volatile
    private var installation: Installation? = null
    internal val processMode: VpnProcessMode
        get() = installation?.mode ?: VpnProcessMode.DISABLED
    private val session: VpnProfileSession?
        get() = installation?.session
    private val coreSession: VpnProfileSession?
        get() = installation?.takeIf { it.mode == VpnProcessMode.CORE }?.session
    private val forwarderSession: VpnProfileSession?
        get() = installation?.takeIf { it.mode == VpnProcessMode.FORWARDER }?.session
    internal val companionTunChannel: CompanionTunChannel?
        get() = session
    internal val companionOwnerBridge: CompanionOwnerBridge?
        get() = coreSession
    private val mutableState = MutableStateFlow(CrossProfileVpnState.Disconnected)
    /** Technical availability of the cross-profile TUN endpoint. */
    val state = mutableState.asStateFlow()

    /** Installs the process mode, local authority check and common profile connection. */
    @Synchronized
    fun install(
        context: Context,
        mode: VpnProcessMode,
        managedProfileUser: () -> Int?,
        hasLocalAuthority: () -> Boolean,
        bridge: ProfileBridge,
    ) {
        require(mode != VpnProcessMode.DISABLED)
        check(installation == null)

        val current = VpnProfileSession(
            context.applicationContext, mutableState, managedProfileUser, hasLocalAuthority, bridge,
        ).takeIf { it.validLocalProfile(mode) }
        installation = Installation(mode, current)
        current?.monitor(mode)
    }

    /** Serves an authorized Primary bridge call under the Companion's original Binder identity. */
    fun coreTunStatus(connectionId: String, nonce: String, companion: IBinder): String? =
        coreSession?.coreTunStatus(connectionId, nonce, companion)

    internal fun reportCoreTun(ready: Boolean, token: String? = null) {
        coreSession?.reportCoreTun(ready, token)
    }

    internal fun isForwarderBackhaulAvailable(): Boolean = forwarderSession?.hasBackhaul() == true

    internal fun handlesForwarderAcknowledgment(): Boolean = forwarderSession != null

    internal fun forwarderAttached(): Boolean = forwarderSession?.forwarderAttached() == true

    internal fun forwarderAttachFailed() {
        forwarderSession?.forwarderAttachFailed()
    }

    private class Installation(val mode: VpnProcessMode, val session: VpnProfileSession?)
}

private class VpnProfileSession(
    private val context: Context,
    private val state: MutableStateFlow<CrossProfileVpnState>,
    private val managedProfileUser: () -> Int?,
    private val hasLocalAuthority: () -> Boolean,
    private val bridge: ProfileBridge,
) : CompanionTunChannel, CompanionOwnerBridge {
    private val userManager = context.getSystemService(UserManager::class.java)
    private val ownUid = Process.myUid()
    private val userId = ownUid / UID_RANGE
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

    fun reportCoreTun(ready: Boolean, token: String?) {
        coreTun = if (ready) token ?: CORE_READY else CORE_STOPPED
    }

    fun validLocalProfile(mode: VpnProcessMode): Boolean = runCatching {
        val manager = userManager ?: return false
        val ownPackage = context.packageManager.getPackagesForUid(ownUid)?.singleOrNull()
        if (ownPackage != context.packageName) return false
        when (mode) {
            VpnProcessMode.CORE -> userId != MAIN_USER && profileHandle(MAIN_USER) in manager.userProfiles &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || manager.isManagedProfile)
            VpnProcessMode.FORWARDER ->
                userId == MAIN_USER && (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !manager.isManagedProfile)
            VpnProcessMode.DISABLED -> false
        }
    }.getOrDefault(false)

    fun monitor(mode: VpnProcessMode) {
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
        val status = peer.sync()
        if (status == null || !peer.isActive()) {
            dropCompanionPeer(peer)
            return
        }
        val applied = synchronized(lock) {
            if (companionPeer !== peer || !peer.fresh(SystemClock.elapsedRealtime())) return@synchronized false
            peer.updateStatus(status)
            if (status.coreTun == CORE_STOPPED || !status.vpnWanted) lease.clear()
            state.value = CrossProfileVpnState.Connected
            true
        }
        if (!applied) dropCompanionPeer(peer)
    }

    private fun openCompanionPeer(): CompanionEndpoint? {
        val connectionId = runCatching { bridge.connectionId() }.getOrNull() ?: return null
        val user = runCatching { managedProfileUser() }.getOrNull() ?: return null
        if (user !in 1..(Int.MAX_VALUE / UID_RANGE)) return null
        val remote = runCatching { bridge.primary() }.getOrNull() ?: return null
        val peer = CompanionEndpoint(user, connectionId, remote)
        if (!runCatching { remote.binder.linkToDeath(peer, 0) }.isSuccess) {
            remote.close()
            return null
        }
        val active = peer.isActive()
        val installed = synchronized(lock) {
            if (!active || !remote.binder.isBinderAlive) return@synchronized false
            companionPeer = peer
            state.value = CrossProfileVpnState.Connecting
            true
        }
        if (!installed) peer.close()
        return peer.takeIf { installed }
    }

    private fun isConnectionActive(connectionId: String): Boolean = localIdentity {
        vpnConnectionActive(connectionId, hasLocalAuthority, bridge::connectionId)
    }

    fun coreTunStatus(connectionId: String, nonce: String, remote: IBinder): String? {
        if (!matchesVpnProfilePeer(ownUid, Binder.getCallingUid(), MAIN_USER) ||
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
                SystemClock.elapsedRealtime() - started >= SESSION_TIMEOUT_MS
            ) return@synchronized false
            previous = primaryPeer
            primaryPeer = peer
            state.value = CrossProfileVpnState.Connected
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

    fun hasBackhaul(): Boolean = availableCompanionPeer() != null

    private fun availableCompanionPeer(): CompanionEndpoint? {
        val peer = currentCompanionPeer() ?: return null
        return synchronized(lock) {
            peer.takeIf { companionPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime()) }
        }
    }

    private fun CompanionEndpoint.hasBackhaul(now: Long): Boolean {
        val primary = status ?: return false
        return primary.coreTun != CORE_STOPPED && primary.vpnWanted && fresh(now) &&
            backhaulRetry?.let { it.connectionId == connectionId && now < it.deadline } != true
    }

    fun forwarderAttached(): Boolean {
        val peer = availableCompanionPeer() ?: return false
        return synchronized(lock) {
            val offered = lease.token ?: return@synchronized false
            companionPeer === peer && peer.hasBackhaul(SystemClock.elapsedRealtime()) && peer.status?.coreTun == offered
        }
    }

    fun forwarderAttachFailed() = synchronized(lock) {
        lease.clear()
        companionPeer?.let {
            backhaulRetry = BackhaulRetry(it.connectionId, SystemClock.elapsedRealtime() + FORWARDER_RETRY_MS)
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
            state.value = CrossProfileVpnState.Disconnected
        }
        peer.unlink()
    }

    private fun dropCompanionPeer(peer: CompanionEndpoint) {
        synchronized(lock) {
            if (companionPeer !== peer) return
            companionPeer = null
            lease.clear()
            state.value = CrossProfileVpnState.Disconnected
        }
        peer.close()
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
            runCatching { localIdentity { endpoint.isActive(nonce) } }.getOrDefault(false)
    }

    private inner class CompanionEndpoint(
        val user: Int,
        val connectionId: String,
        private val remote: PrimaryConnection,
    ) : ICompanionVpnEndpoint.Stub(), IBinder.DeathRecipient {
        val nonce: String = UUID.randomUUID().toString()

        var status: PrimaryStatus? = null
            private set
        @Volatile
        private var lastResponseAt = SystemClock.elapsedRealtime()

        override fun binderDied() = dropCompanionPeer(this)
        fun close() {
            try {
                remote.binder.unlinkToDeath(this, 0)
            } finally {
                remote.close()
            }
        }

        fun sync(): PrimaryStatus? = runCatching { remote.sync(nonce, this) }.getOrNull()

        fun fresh(now: Long): Boolean = now - lastResponseAt < SESSION_TIMEOUT_MS

        fun isActive(): Boolean =
            remote.binder.isBinderAlive && fresh(SystemClock.elapsedRealtime()) && isConnectionActive(connectionId)

        fun updateStatus(status: PrimaryStatus) {
            this.status = status
            lastResponseAt = SystemClock.elapsedRealtime()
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
            val answer = localIdentity {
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
            if (!matchesVpnProfilePeer(ownUid, Binder.getCallingUid(), user)) return false
            if (isActive()) return true
            dropCompanionPeer(this)
            return false
        }
    }

    private data class BackhaulRetry(val connectionId: String, val deadline: Long)
}

private inline fun <T> localIdentity(block: () -> T): T {
    val identity = Binder.clearCallingIdentity()
    return try {
        block()
    } finally {
        Binder.restoreCallingIdentity(identity)
    }
}

private fun validNonce(value: String): Boolean =
    value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

private fun profileHandle(userId: Int): UserHandle = UserHandle.getUserHandleForUid(userId * UID_RANGE)

internal fun matchesVpnProfilePeer(localUid: Int, callerUid: Int, expectedUser: Int): Boolean =
    callerUid >= 0 && localUid >= 0 && localUid / UID_RANGE != expectedUser &&
        callerUid / UID_RANGE == expectedUser && callerUid % UID_RANGE == localUid % UID_RANGE

internal inline fun vpnConnectionActive(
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

private const val MAIN_USER = 0
private const val UID_RANGE = 100_000
private const val CORE_STOPPED = "stopped"
private const val CORE_READY = "ready"
private const val REFRESH_INTERVAL_MS = 2_000L
private const val SESSION_TIMEOUT_MS = 6_000L
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
