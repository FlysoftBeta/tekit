package app.tekit.vpn

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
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
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class CrossProfileVpnState { Disconnected, Connecting, Connected }

/** Process-local entry points for the Primary core and the Main User VPN. */
object CrossProfileVpnSession {
    const val AUTHORIZATION_ACTION = "app.tekit.vpn.AUTHORIZE_COMPANION"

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
    val state = mutableState.asStateFlow()
    private val mutableVpnWanted = MutableStateFlow<Boolean?>(null)
    /** The current authenticated Primary intent as observed by the Companion. */
    val vpnWanted: StateFlow<Boolean?> = mutableVpnWanted.asStateFlow()

    /** Installs the process mode and the cross-profile channels allowed by the local Android identity. */
    @Synchronized
    fun install(
        context: Context,
        mode: VpnProcessMode,
        managedProfileUser: () -> Int?,
        hasForwarderAuthority: () -> Boolean = { false },
    ) {
        require(mode != VpnProcessMode.DISABLED)
        check(installation == null)

        val current = VpnProfileSession(
            context.applicationContext, mutableState, mutableVpnWanted, managedProfileUser, hasForwarderAuthority,
        ).takeIf { it.validLocalProfile(mode) }
        installation = Installation(mode, current)
        current?.monitor()
    }

    /** Publishes the Primary's VPN intent independently of whether its core is running. */
    fun setVpnWanted(wanted: Boolean) {
        coreSession?.setVpnWanted(wanted)
    }

    /**
     * Starts the user-facing grant flow through an Android-managed cross-profile intent filter.
     * Include DEFAULT and the session URI's content scheme in the allowed filter.
     */
    fun authorizationIntent(context: Context, receiverClass: Class<out Activity>): Intent? {
        val current = coreSession ?: return null
        if (context.packageName != current.context.packageName || !current.primarySourceAvailable()) return null
        return runCatching {
            val receiver = ComponentName(context, receiverClass)
            // Keep Android's implicit resolution from offering this profile's own receiver.
            context.packageManager.setComponentEnabledSetting(
                receiver,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
            Intent(AUTHORIZATION_ACTION, current.qualifiedUri(current.userId))
                .addCategory(Intent.CATEGORY_DEFAULT)
                .addFlags(READ or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }.getOrNull()
    }

    /** Releases the Companion's persisted grant or revokes the Primary's outgoing grant. */
    suspend fun disconnect() {
        session?.disconnect()
    }

    fun incomingGrant(intent: Intent): Uri? {
        if (intent.action != AUTHORIZATION_ACTION) return null
        return forwarderSession?.incomingGrant(intent.data, intent.flags)
    }

    /** Rechecks authorization inside the serialized write, immediately before storing the grant. */
    suspend fun acceptGrant(uri: Uri, canPersist: () -> Boolean): Boolean =
        session?.acceptGrant(uri, canPersist) == true

    internal fun reportCoreTun(ready: Boolean, token: String? = null) {
        coreSession?.reportCoreTun(ready, token)
    }

    internal fun isForwarderBackhaulAvailable(): Boolean = forwarderSession?.hasBackhaul() == true

    internal fun handlesForwarderAcknowledgment(): Boolean = forwarderSession != null

    internal fun forwarderAttached(): Boolean = session?.forwarderAttached() == true

    internal fun forwarderAttachFailed() {
        session?.forwarderAttachFailed()
    }

    internal fun connect(callerPackage: String?, nonce: String, endpoint: IBinder): String? =
        coreSession?.connect(callerPackage, nonce, endpoint)

    private class Installation(val mode: VpnProcessMode, val session: VpnProfileSession?)
}

private class VpnProfileSession(
    val context: Context,
    private val state: MutableStateFlow<CrossProfileVpnState>,
    private val vpnWanted: MutableStateFlow<Boolean?>,
    private val managedProfileUser: () -> Int?,
    private val hasForwarderAuthority: () -> Boolean,
) : CompanionTunChannel, CompanionOwnerBridge {
    private val userManager = context.getSystemService(UserManager::class.java)
    private val ownUid = Process.myUid()
    val userId = ownUid / UID_RANGE
    private val store by lazy { context.getSharedPreferences("vpn-profile-session", Context.MODE_PRIVATE) }
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val companionUpdates = Mutex()
    private val lock = Any()
    private val lease = PublishedTun<ParcelFileDescriptor>()
    private val owners by lazy { ConnectionOwners(context) }
    private var primaryPeer: PrimaryPeer? = null
    private var companionPeer: CompanionEndpoint? = null
    private var grantRevision = 0L
    private var companionDisconnecting = false
    private var primaryAttempt = 0L
    private var retryAfter = 0L

    @Volatile
    private var coreTunStatus = CORE_STOPPED

    @Volatile
    private var primaryVpnWanted: Boolean? = null

    fun setVpnWanted(wanted: Boolean) {
        primaryVpnWanted = wanted
    }

    fun reportCoreTun(ready: Boolean, token: String?) {
        coreTunStatus = if (ready) token ?: CORE_READY else CORE_STOPPED
    }

    fun validLocalProfile(mode: VpnProcessMode = VpnProcessMode.current): Boolean = runCatching {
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

    fun primarySourceAvailable(): Boolean = runCatching {
        matchesVpnSource(userId, managedProfileUser) {
            val manager = userManager ?: return@matchesVpnSource false
            validLocalProfile(VpnProcessMode.CORE) && manager.isUserUnlocked &&
                manager.isUserUnlocked(profileHandle(MAIN_USER))
        }
    }.getOrDefault(false)

    private fun companionSourceAvailable(peerUser: Int): Boolean = runCatching {
        matchesVpnSource(peerUser, managedProfileUser) {
            val manager = userManager ?: return@matchesVpnSource false
            val profile = profileHandle(peerUser)
            manager.isUserUnlocked && profile in manager.userProfiles &&
                !manager.isQuietModeEnabled(profile) && manager.isUserUnlocked(profile)
        }
    }.getOrDefault(false)

    private fun localUri(sourceUser: Int): Uri =
        Uri.parse("content://${context.packageName}.vpn-session/connect/$sourceUser")

    fun qualifiedUri(sourceUser: Int): Uri =
        localUri(sourceUser).buildUpon()
            .encodedAuthority("$sourceUser@${context.packageName}.vpn-session")
            .build()

    fun incomingGrant(uri: Uri?, flags: Int): Uri? {
        val required = READ or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        val forbidden = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        if ((flags and required) != required || (flags and forbidden) != 0) return null
        val peerUser = uri?.userInfo?.toIntOrNull() ?: return null
        return uri.takeIf { it == qualifiedUri(peerUser) && companionSourceAvailable(peerUser) }
    }

    suspend fun acceptGrant(uri: Uri, canPersist: () -> Boolean): Boolean {
        val acceptedRevision = AtomicReference<Long?>(null)
        val result = CompletableDeferred<Long?>()
        val persist = worker.launch {
            val revision = companionUpdates.withLock { persistGrant(uri, canPersist) }
            acceptedRevision.set(revision)
            if (!result.complete(revision) && revision != null) abandonGrantAttempt(revision)
        }
        var connected = false
        try {
            connected = withTimeoutOrNull(AUTHORIZATION_TIMEOUT_MS) {
                val accepted = result.await() ?: return@withTimeoutOrNull false
                state.first {
                    synchronized(lock) {
                        grantRevision != accepted ||
                            (companionPeer?.revision == accepted && it == CrossProfileVpnState.Connected)
                    }
                }
                synchronized(lock) {
                    companionPeer?.revision == accepted && state.value == CrossProfileVpnState.Connected
                }
            } ?: false
            return connected
        } finally {
            if (!connected) {
                result.cancel()
                persist.cancel()
                acceptedRevision.get()?.let(::abandonGrantAttempt)
            }
        }
    }

    private fun abandonGrantAttempt(revision: Long) {
        synchronized(lock) {
            if (revision == grantRevision) resetCompanionGrant()
        }
    }

    private suspend fun persistGrant(uri: Uri, canPersist: () -> Boolean): Long? {
        try {
            val peerUser = uri.userInfo?.toIntOrNull() ?: return null
            if (VpnProcessMode.current != VpnProcessMode.FORWARDER || !validLocalProfile() ||
                uri != qualifiedUri(peerUser)
            ) return null
            val previousUser = store.getInt(PEER_USER, -1)
            val local = localUri(peerUser)
            val hadPersistedGrant = context.contentResolver.persistedUriPermissions.any {
                it.isReadPermission && (it.uri == uri || it.uri == local)
            }
            currentCoroutineContext().ensureActive()
            if (!canPersist() || !companionSourceAvailable(peerUser)) return null
            context.contentResolver.takePersistableUriPermission(uri, READ)
            var committed = false
            try {
                currentCoroutineContext().ensureActive()
                if (!canPersist() || !companionSourceAvailable(peerUser)) return null
                if (!store.edit().putInt(PEER_USER, peerUser).commit()) return null
                committed = true
                val revision = synchronized(lock) { resetCompanionGrant() }
                if (previousUser >= 0 && previousUser != peerUser) {
                    runCatching {
                        context.contentResolver.releasePersistableUriPermission(qualifiedUri(previousUser), READ)
                    }
                }
                return revision
            } finally {
                if (!committed && !hadPersistedGrant) {
                    runCatching { context.contentResolver.releasePersistableUriPermission(uri, READ) }
                }
            }
        } catch (canceled: kotlinx.coroutines.CancellationException) {
            throw canceled
        } catch (_: RuntimeException) {
            return null
        }
    }

    fun monitor() {
        worker.launch {
            var refresh: Job? = null
            while (true) {
                if (VpnProcessMode.current == VpnProcessMode.CORE) {
                    val peer = synchronized(lock) { primaryPeer }
                    if (peer != null && (!primaryAuthorized(peer.uid, peer.pid) || !peer.companionIsActive())) {
                        dropPrimaryPeer(peer)
                    }
                } else {
                    val peer = synchronized(lock) { companionPeer }
                    if (peer != null &&
                        (!peer.fresh(SystemClock.elapsedRealtime()) || !companionSourceAvailable(peer.user))
                    ) {
                        dropCompanionPeer(peer)
                    }
                    if (refresh?.isActive != true && userManager?.isUserUnlocked == true) {
                        val revision = synchronized(lock) { grantRevision }
                        refresh = worker.launch { runCatching { refreshCompanion(revision) } }
                    }
                }
                delay(2_000)
            }
        }
    }

    private fun refreshCompanion(revision: Long) {
        val peerUser = store.getInt(PEER_USER, -1)
        val existing = synchronized(lock) {
            if (companionDisconnecting || revision != grantRevision) return
            companionPeer
        }
        if (existing != null && existing.user == peerUser) {
            if (companionAuthorized(peerUser)) {
                val status = existing.readPrimaryStatus()
                if (status != null && companionAuthorized(peerUser)) {
                    synchronized(lock) {
                        if (companionPeer === existing && existing.remote?.isBinderAlive == true &&
                            existing.fresh(SystemClock.elapsedRealtime())
                        ) {
                            updateCompanionStatus(existing, status)
                        }
                    }
                    return
                }
            }
            dropCompanionPeer(existing)
        }
        if (!companionAuthorized(peerUser)) return

        val endpoint = CompanionEndpoint(peerUser, revision, UUID.randomUUID().toString())
        synchronized(lock) {
            if (companionDisconnecting || revision != grantRevision) return
            companionPeer = endpoint
            state.value = CrossProfileVpnState.Connecting
        }
        val reply = runCatching {
            context.contentResolver.acquireUnstableContentProviderClient(qualifiedUri(peerUser))?.use { provider ->
                provider.call(CONNECT, endpoint.nonce, Bundle().apply { putBinder(ENDPOINT, endpoint) })
                    ?.getString(PROOF)
            }
        }.getOrNull()
        val status = if (reply == endpoint.nonce && companionAuthorized(peerUser)) {
            endpoint.readPrimaryStatus()
        } else {
            null
        }
        if (status == null || !companionAuthorized(peerUser)) {
            dropCompanionPeer(endpoint)
            return
        }
        val connected = synchronized(lock) {
            if (companionPeer === endpoint && endpoint.remote?.isBinderAlive == true &&
                endpoint.fresh(SystemClock.elapsedRealtime())
            ) {
                updateCompanionStatus(endpoint, status)
                state.value = CrossProfileVpnState.Connected
                true
            } else {
                false
            }
        }
        if (!connected) dropCompanionPeer(endpoint)
    }

    private fun updateCompanionStatus(endpoint: CompanionEndpoint, status: PrimaryVpnStatus) {
        endpoint.updateStatus(status.coreTun)
        vpnWanted.value = status.wanted
        if (status.coreTun == CORE_STOPPED || status.wanted != true) lease.clear()
    }

    private fun companionAuthorized(peerUser: Int): Boolean = localIdentity {
        runCatching {
            if (!companionSourceAvailable(peerUser)) return@runCatching false
            val uri = qualifiedUri(peerUser)
            context.checkUriPermission(uri, Process.myPid(), ownUid, READ) == PackageManager.PERMISSION_GRANTED &&
                context.contentResolver.persistedUriPermissions.any {
                    it.isReadPermission && (it.uri == uri || it.uri == localUri(peerUser))
                }
        }.getOrDefault(false)
    }

    private fun primaryAuthorized(uid: Int, pid: Int): Boolean = localIdentity {
        runCatching {
            val uri = localUri(userId)
            matchesVpnProfilePeer(ownUid, uid, MAIN_USER) && primarySourceAvailable() &&
                context.checkUriPermission(uri, pid, uid, READ) == PackageManager.PERMISSION_GRANTED &&
                context.contentResolver.outgoingPersistedUriPermissions.any {
                    it.isReadPermission && (it.uri == uri || it.uri == qualifiedUri(userId))
                }
        }.getOrDefault(false)
    }

    fun connect(callerPackage: String?, nonce: String, endpointBinder: IBinder): String? {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (callerPackage != context.packageName || !primaryAuthorized(uid, pid) || !validNonce(nonce)) return null
        val endpoint = ICompanionVpnEndpoint.Stub.asInterface(endpointBinder) ?: return null
        val attempt = synchronized(lock) { ++primaryAttempt }
        val started = SystemClock.elapsedRealtime()
        val peer = PrimaryPeer(endpoint, uid, pid, nonce)
        val accepted = runCatching {
            localIdentity { endpoint.authenticate(nonce, peer) } == nonce && localIdentity { endpoint.isActive(nonce) }
        }.getOrDefault(false)
        if (!accepted) return null
        if (!runCatching { endpointBinder.linkToDeath(peer, 0) }.isSuccess) return null
        if (!primaryAuthorized(uid, pid)) {
            peer.unlink()
            return null
        }
        synchronized(lock) {
            if (attempt != primaryAttempt || !endpointBinder.isBinderAlive ||
                SystemClock.elapsedRealtime() - started >= SESSION_TIMEOUT_MS
            ) {
                endpointBinder.unlinkToDeath(peer, 0)
                return null
            }
            primaryPeer?.unlink()
            primaryPeer = peer
            state.value = CrossProfileVpnState.Connected
        }
        return nonce
    }

    override suspend fun offer(tun: ParcelFileDescriptor, token: String) {
        val peer = checkNotNull(availableCompanionPeer()) { "Companion VPN session is disconnected" }
        synchronized(lock) {
            check(companionPeer === peer) { "Companion VPN session is disconnected" }
            check(peer.status != CORE_STOPPED && state.value == CrossProfileVpnState.Connected &&
                vpnWanted.value == true && peer.remote?.isBinderAlive == true)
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
        if (tag.isNullOrBlank() || currentPrimaryPeer() !== peer) {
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

    fun hasBackhaul(): Boolean = hasForwarderAuthority() && availableCompanionPeer() != null

    private fun availableCompanionPeer(): CompanionEndpoint? {
        val active = synchronized(lock) {
            companionPeer?.takeIf { state.value == CrossProfileVpnState.Connected }
        } ?: return null
        val now = SystemClock.elapsedRealtime()
        if (active.remote?.isBinderAlive != true || !active.fresh(now) || !companionAuthorized(active.user)) {
            dropCompanionPeer(active)
            return null
        }
        return synchronized(lock) {
            val checkedAt = SystemClock.elapsedRealtime()
            active.takeIf {
                companionPeer === active && active.status != CORE_STOPPED &&
                    vpnWanted.value == true && active.fresh(checkedAt) && checkedAt >= retryAfter
            }
        }
    }

    fun forwarderAttached(): Boolean {
        val peer = availableCompanionPeer() ?: return false
        return synchronized(lock) {
            val offered = lease.token ?: return@synchronized false
            companionPeer === peer && peer.fresh(SystemClock.elapsedRealtime()) && peer.status == offered
        }
    }

    fun forwarderAttachFailed() = synchronized(lock) {
        lease.clear()
        retryAfter = SystemClock.elapsedRealtime() + FORWARDER_RETRY_MS
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        if (VpnProcessMode.current == VpnProcessMode.CORE) {
            synchronized(lock) {
                primaryAttempt++
                primaryPeer?.let(::dropPrimaryPeer)
            }
            try {
                context.revokeUriPermission(localUri(userId), READ)
            } finally {
                synchronized(lock) {
                    primaryAttempt++
                    primaryPeer?.let(::dropPrimaryPeer)
                }
            }
        } else {
            companionUpdates.withLock {
                synchronized(lock) {
                    companionDisconnecting = true
                    resetCompanionGrant()
                }
                try {
                    val peerUser = store.getInt(PEER_USER, -1)
                    if (peerUser >= 0) {
                        runCatching {
                            context.contentResolver.releasePersistableUriPermission(qualifiedUri(peerUser), READ)
                        }
                    }
                    check(store.edit().remove(PEER_USER).commit()) { "Could not clear VPN session grant" }
                } finally {
                    synchronized(lock) {
                        companionDisconnecting = false
                        resetCompanionGrant()
                    }
                }
            }
        }
    }

    private fun currentPrimaryPeer(): PrimaryPeer? {
        val peer = synchronized(lock) { primaryPeer } ?: return null
        if (peer.endpoint.asBinder().isBinderAlive && primaryAuthorized(peer.uid, peer.pid)) return peer
        dropPrimaryPeer(peer)
        return null
    }

    private fun dropPrimaryPeer(peer: PrimaryPeer) = synchronized(lock) {
        if (primaryPeer !== peer) return@synchronized
        primaryPeer = null
        peer.unlink()
        state.value = CrossProfileVpnState.Disconnected
    }

    private fun dropCompanionPeer(peer: CompanionEndpoint) = synchronized(lock) {
        if (companionPeer !== peer) return@synchronized
        companionPeer = null
        peer.remote?.unlinkToDeath(peer, 0)
        lease.clear()
        vpnWanted.value = null
        state.value = CrossProfileVpnState.Disconnected
    }

    /** Invalidates candidates associated with the previous grant selection. */
    private fun resetCompanionGrant(): Long {
        companionPeer?.let(::dropCompanionPeer)
        retryAfter = 0
        return ++grantRevision
    }

    private inner class PrimaryPeer(
        val endpoint: ICompanionVpnEndpoint,
        val uid: Int,
        val pid: Int,
        val nonce: String,
    ) : IPrimaryVpnEndpoint.Stub(), IBinder.DeathRecipient {
        override fun binderDied() = dropPrimaryPeer(this)
        fun unlink() { endpoint.asBinder().unlinkToDeath(this, 0) }

        override fun status(challenge: String): Bundle? =
            if (Binder.getCallingUid() == uid && nonce == challenge && currentPrimaryPeer() === this) {
                val coreTun = coreTunStatus
                val visibleTun = if (coreTun == CORE_STOPPED || coreTun.startsWith("$nonce/")) {
                    coreTun
                } else {
                    CORE_READY
                }
                Bundle().apply {
                    putString(CORE_TUN_STATUS, visibleTun)
                    putInt(VPN_WANTED, encodeVpnWanted(primaryVpnWanted))
                }
            } else {
                null
            }

        fun companionIsActive(): Boolean =
            runCatching { endpoint.isActive(nonce) }.getOrDefault(false)
    }

    private inner class CompanionEndpoint(val user: Int, val revision: Long, val nonce: String) :
        ICompanionVpnEndpoint.Stub(), IBinder.DeathRecipient {
        @Volatile
        var remote: IBinder? = null
            private set
        @Volatile
        var status = CORE_STOPPED
            private set
        @Volatile
        private var lastResponseAt = SystemClock.elapsedRealtime()

        override fun binderDied() = dropCompanionPeer(this)

        fun readPrimaryStatus(): PrimaryVpnStatus? = runCatching {
            val status = IPrimaryVpnEndpoint.Stub.asInterface(remote)?.status(nonce) ?: return null
            val coreTun = status.getString(CORE_TUN_STATUS) ?: return null
            PrimaryVpnStatus(coreTun, decodeVpnWanted(status.getInt(VPN_WANTED, VPN_WANTED_UNKNOWN)))
        }.getOrNull()

        fun fresh(now: Long): Boolean = now - lastResponseAt < SESSION_TIMEOUT_MS

        fun updateStatus(status: String) {
            this.status = status
            lastResponseAt = SystemClock.elapsedRealtime()
        }

        override fun authenticate(challenge: String, primary: IBinder): String? {
            if (challenge != nonce || !authorizedCaller()) return null
            return synchronized(lock) {
                if (companionPeer !== this || remote != null) return@synchronized null
                primary.linkToDeath(this, 0)
                remote = primary
                challenge
            }
        }

        override fun isActive(challenge: String): Boolean =
            challenge == nonce && authorizedCaller() &&
                synchronized(lock) { companionPeer === this && remote?.isBinderAlive == true }

        override fun take(token: Array<String?>): ParcelFileDescriptor? {
            if (token.size != 1 || !authorizedCaller()) return null
            return synchronized(lock) {
                if (companionPeer !== this || state.value != CrossProfileVpnState.Connected) return@synchronized null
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
                companionPeer === this && state.value == CrossProfileVpnState.Connected && lease.isPublished
            }
            if (!published) return null
            return localIdentity {
                runCatching {
                    owners.resolve(
                        protocol,
                        InetSocketAddress(InetAddress.getByAddress(source), sourcePort),
                        InetSocketAddress(InetAddress.getByAddress(target), targetPort),
                    )
                }.getOrNull()
            }
        }

        private fun authorizedCaller(): Boolean {
            if (!matchesVpnProfilePeer(ownUid, Binder.getCallingUid(), user)) return false
            if (companionAuthorized(user)) return true
            dropCompanionPeer(this)
            return false
        }
    }
}

private data class PrimaryVpnStatus(val coreTun: String, val wanted: Boolean?)

internal fun encodeVpnWanted(wanted: Boolean?): Int = when (wanted) {
    true -> 1
    false -> 0
    null -> VPN_WANTED_UNKNOWN
}

internal fun decodeVpnWanted(encoded: Int): Boolean? = when (encoded) {
    1 -> true
    0 -> false
    else -> null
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

internal inline fun matchesVpnSource(
    sourceUser: Int,
    managedProfileUser: () -> Int?,
    isAvailable: () -> Boolean,
): Boolean = sourceUser in 1..(Int.MAX_VALUE / UID_RANGE) && managedProfileUser() == sourceUser && isAvailable()

internal fun matchesVpnProfilePeer(localUid: Int, callerUid: Int, expectedUser: Int): Boolean =
    callerUid >= 0 && localUid >= 0 && localUid / UID_RANGE != expectedUser &&
        callerUid / UID_RANGE == expectedUser && callerUid % UID_RANGE == localUid % UID_RANGE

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

internal const val CONNECT = "connect-vpn-session"
internal const val ENDPOINT = "endpoint"
internal const val PROOF = "proof"
private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
private const val MAIN_USER = 0
private const val UID_RANGE = 100_000
private const val PEER_USER = "primary-user"
private const val CORE_STOPPED = "stopped"
private const val CORE_READY = "ready"
private const val CORE_TUN_STATUS = "coreTun"
private const val VPN_WANTED = "vpnWanted"
private const val VPN_WANTED_UNKNOWN = -1
private const val AUTHORIZATION_TIMEOUT_MS = 10_000L
private const val SESSION_TIMEOUT_MS = 6_000L
private const val FORWARDER_RETRY_MS = 15_000L
private val SUPPORTED_PROTOCOLS = setOf(6, 17)
private val ADDRESS_SIZES = setOf(4, 16)
