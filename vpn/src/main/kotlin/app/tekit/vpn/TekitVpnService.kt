package app.tekit.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import app.tekit.mihomo.CoreOverrides
import app.tekit.mihomo.MihomoCore
import app.tekit.mihomo.MihomoException
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import app.tekit.rewriter.CertEntry
import app.tekit.rewriter.CertSource
import app.tekit.rewriter.Certificates
import app.tekit.rewriter.RewriterMode
import app.tekit.rewriter.RewriterPolicy
import app.tekit.rewriter.RewriterServer
import app.tekit.rewriter.rules.Rules
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The device-side VPN. In the core role it establishes the main TUN and runs the mihomo kernel and
 * the rewriter that terminates the OEM TLS connections. In the forwarder role it only establishes
 * the Main User TUN while [ForwarderBackhaulRegistry] reports an authenticated session and offers
 * its descriptor and per-TUN token through [CompanionTunChannelRegistry]. Session loss stops the
 * forwarder and releases its TUN. Start, stop,
 * reload and kernel changes run on [VpnController.worker]; the blocking companion TUN calls and
 * the forwarder offer wait run off it. The App only sends start/stop/reload intents and observes
 * [VpnController].
 */
class TekitVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + VpnController.worker)
    private var rewriter: RewriterServer? = null
    private var coreOverrides: CoreOverrides? = null
    private var coreProfile: String? = null
    private var connectionOwners: ConnectionOwners? = null
    private var latestStartId = 0
    private var forwarderTun: ParcelFileDescriptor? = null
    private var forwarderToken: String? = null
    private var forwardTunToken: String? = null
    private var offerJob: Job? = null
    private var companionPollJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (VpnProcessMode.current == VpnProcessMode.DISABLED) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // START_STICKY can restart the service before the user unlocks the device. The profile is in
        // device-protected storage, but the App state is not, so the service declines and the App
        // starts it again after the unlock.
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) {
            Log.i(TAG, "Deferring the VPN until the user unlocks the device")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val action = intent?.action
        return when {
            action == VpnController.ACTION_STOP -> {
                scope.launch {
                    tearDown()
                    stopSelf(startId)
                }
                START_NOT_STICKY
            }
            action == VpnController.ACTION_RELOAD -> {
                scope.launch { reloadKernel() }
                START_NOT_STICKY
            }
            intent == null || action == VpnController.ACTION_START || action == SERVICE_INTERFACE -> {
                val foregroundError = enterForeground()
                scope.launch {
                    latestStartId = startId
                    bringUp(foregroundError)
                }
                START_STICKY
            }
            else -> START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        scope.launch {
            if (VpnProcessMode.current != VpnProcessMode.DISABLED) tearDown()
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.launch {
            try {
                if (VpnProcessMode.current != VpnProcessMode.DISABLED) {
                    tearDown(VpnController.state.value as? VpnState.Failed)
                }
            } finally {
                scope.cancel()
            }
        }
        super.onDestroy()
    }

    private suspend fun bringUp(foregroundError: Exception?) {
        try {
            if (foregroundError != null) throw foregroundError
            if (VpnController.state.value is VpnState.Running) return
            VpnController.starting()
            if (VpnProcessMode.current == VpnProcessMode.FORWARDER) {
                if (!ForwarderBackhaulRegistry.backhaul.isAvailable()) {
                    Log.i(TAG, "not starting the forwarder without a Companion VPN session")
                    declineForwarderStart()
                    return
                }
                bringUpForwarder()
                return
            }

            val config = VpnStateSource.current()
                ?: throw IllegalStateException("the App has not published VpnConfig")
            if (BuildConfig.DEFAULT_REWRITER_PEM.isEmpty()) {
                throw IllegalStateException(
                    "the rewriter certificate is missing; place iflytek.pem in " +
                        "develop/release/cert and rebuild",
                )
            }
            val store = ProfileStore(this)
            store.prepare()
            // mihomo serves the dashboard itself; an empty directory would answer /ui with nothing.
            val uiDir = try {
                UiAssets.install(this)
            } catch (error: Exception) {
                throw IllegalStateException("could not install the mihomo dashboard assets", error)
            }
            val policy: () -> RewriterPolicy = {
                (VpnStateSource.current()?.toPolicy() ?: RewriterPolicy())
                    .copy(localAdmin = LocalAdminController.active.value)
            }
            val rules = Rules.create(policy, AndroidMockAssets(this), LocalAdminController::onCheckServed)
            val server = RewriterServer(
                rules = rules,
                certificates = Certificates(
                    listOf(
                        CertEntry(
                            "*.${Rules.HOST_API}",
                            CertSource.Pem(BuildConfig.DEFAULT_REWRITER_PEM),
                        ),
                    ),
                ),
                mode = RewriterMode.CONNECT,
            )
            rewriter = server
            val rewriterPort = server.start()
            val profile = store.read()
            val secret = randomSecret()
            val rewriterRules = MihomoRules.render(rules.hostPatterns)
            applyFindProcess(config.findProcess)
            establishTun().use { tun ->
                val overrides = CoreOverrides(
                    tunFd = tun.detachFd(),
                    rewriterPort = rewriterPort,
                    rewriterRules = rewriterRules,
                    controller = CONTROLLER,
                    secret = secret,
                    uiDir = uiDir.absolutePath,
                    findProcess = config.findProcess,
                )
                startCore(overrides, store.homeDir.absolutePath, profile)
                coreProfile = profile
            }

            VpnController.running(VpnState.Running(CONTROLLER, secret, rewriterPort))
            CrossProfileVpnSession.reportCoreTun(ready = true)
            startCompanionTunWatcher()
        } catch (error: Exception) {
            fail("Could not start VPN", error)
        } catch (error: LinkageError) {
            fail("Could not load VPN kernel", error)
        }
    }

    /**
     * Establishes the main user TUN, assigns it a token and offers the descriptor with that token
     * to the session. The service keeps the descriptor and the VPN alive. The session duplicates the
     * descriptor for the core role.
     */
    private fun bringUpForwarder() {
        val tun = establishTun()
        if (!ForwarderBackhaulRegistry.backhaul.isAvailable()) {
            Log.i(TAG, "not keeping the forwarder TUN without a Companion VPN session")
            closeCompanionDescriptor(tun)
            declineForwarderStart()
            return
        }
        val token = UUID.randomUUID().toString()
        forwarderTun = tun
        forwarderToken = token
        VpnController.running(VpnState.Running(FORWARDER_CONTROLLER, "", 0))
        startForwarderOfferLoop(tun)
    }

    /** Ends a forwarder start that must not keep a TUN without a Companion VPN session. */
    private fun declineForwarderStart() {
        VpnController.ended(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(latestStartId)
    }

    /**
     * Applies a new profile and the current process-lookup setting to the running kernel. The TUN
     * descriptor, controller, secret and rewriter port stay unchanged, so the VPN interface never
     * goes down and the controller endpoint survives a reload.
     */
    private suspend fun reloadKernel() {
        if (VpnProcessMode.current == VpnProcessMode.FORWARDER) {
            VpnController.dismissKernelReload()
            return
        }
        val running = coreOverrides
        if (running == null) {
            VpnController.reloadFailed("VPN is not running")
            return
        }
        VpnController.reloading()
        var applying = false
        try {
            val config = VpnStateSource.current()
                ?: throw IllegalStateException("the App has not published VpnConfig")
            val store = ProfileStore(this)
            store.prepare()
            val overrides = running.copy(findProcess = config.findProcess)
            val profile = store.read()
            MihomoCore.validate(store.homeDir.absolutePath, profile)?.let { throw MihomoException(it) }
            applyFindProcess(config.findProcess)
            applying = true
            MihomoCore.start(store.homeDir.absolutePath, profile, overrides)
            coreOverrides = overrides
            coreProfile = profile
            VpnController.reloadSucceeded()
            Log.i(TAG, "mihomo profile reloaded")
        } catch (error: MihomoException) {
            Log.e(TAG, "Could not reload the mihomo profile", error)
            if (applying) fail("Could not reload the VPN kernel", error)
            else VpnController.reloadFailed("could not reload the mihomo profile: ${error.describe()}")
        } catch (error: LinkageError) {
            Log.e(TAG, "Could not load the VPN kernel for a reload", error)
            if (applying) fail("Could not load the VPN kernel", error)
            else VpnController.reloadFailed("could not load the VPN kernel: ${error.describe()}")
        } catch (error: Exception) {
            Log.e(TAG, "Could not read the mihomo profile for a reload", error)
            if (applying) fail("Could not reload the VPN kernel", error)
            else VpnController.reloadFailed("could not read the mihomo profile: ${error.describe()}")
        }
    }

    /**
     * Samples the companion channel while the core runs. Each sample is applied on
     * [VpnController.worker], so it serializes with reload and teardown. The synchronous channel
     * call runs on the IO dispatcher.
     */
    private fun startCompanionTunWatcher() {
        companionPollJob?.cancel()
        companionPollJob = scope.launch {
            var backoff = COMPANION_POLL_MS
            while (isActive) {
                delay(backoff)
                val channel = CompanionTunChannelRegistry.channel
                val sample = if (channel == null) CompanionTunRead.Unavailable else sampleCompanionTun(channel)
                if (sample is CompanionTunRead.Unavailable && forwardTunToken == null) {
                    backoff = nextBackoff(backoff, MAX_BACKOFF_MS)
                    continue
                }
                backoff = COMPANION_POLL_MS
                val present = sample as? CompanionTunRead.Present
                val policySample = when (sample) {
                    CompanionTunRead.Unavailable -> CompanionTunSample.Unavailable
                    CompanionTunRead.Absent -> CompanionTunSample.Absent
                    is CompanionTunRead.Present -> CompanionTunSample.Offered(sample.lease.token)
                }
                when (companionTunAction(forwardTunToken, policySample)) {
                    CompanionTunAction.Keep -> Unit
                    CompanionTunAction.Discard -> closeCompanionDescriptor(present!!.lease.fd)
                    CompanionTunAction.Attach, CompanionTunAction.Replace ->
                        applyForwardTun(present!!.lease.fd, present.lease.token)
                    CompanionTunAction.Detach -> applyForwardTun(null, null)
                }
            }
        }
    }

    /** Bounds the wait on Binder and closes a descriptor returned after the caller's deadline. */
    private suspend fun sampleCompanionTun(channel: CompanionTunChannel): CompanionTunRead {
        val pending = AtomicReference<ParcelFileDescriptor?>()
        fun closePending() {
            pending.getAndSet(null)?.let(::closeCompanionDescriptor)
        }
        try {
            val sample = withTimeoutOrNull(COMPANION_READ_TIMEOUT_MS) {
                if (!companionReadInFlight.compareAndSet(false, true)) return@withTimeoutOrNull null
                suspendCancellableCoroutine<CompanionTunRead> { caller ->
                    scope.launch(Dispatchers.IO) {
                        val sample = try {
                            val lease = channel.take()
                            if (lease != null) {
                                pending.set(lease.fd)
                                CompanionTunRead.Present(lease)
                            } else {
                                CompanionTunRead.Absent
                            }
                        } catch (error: Exception) {
                            Log.w(TAG, "Could not take the companion TUN", error)
                            CompanionTunRead.Unavailable
                        }
                        caller.resume(sample) { closePending() }
                    }.invokeOnCompletion { companionReadInFlight.set(false) }
                }
            } ?: CompanionTunRead.Unavailable
            if (sample is CompanionTunRead.Present) pending.set(null)
            return sample
        } finally {
            closePending()
        }
    }

    /**
     * Re-applies the current profile to the running kernel with [forward] as the second TUN, or
     * without a second TUN when [forward] is null, and records [token] as the token of the attached
     * second TUN. The top-level TUN descriptor, rewriter port, controller and secret stay as they
     * are in [coreOverrides].
     */
    private suspend fun applyForwardTun(forward: ParcelFileDescriptor?, token: String?) {
        val running = coreOverrides
        val profile = coreProfile
        if (running == null || profile == null) {
            forward?.let(::closeCompanionDescriptor)
            return
        }
        val store = ProfileStore(this)
        val forwardFd = try {
            forward?.detachFd()
        } catch (error: Exception) {
            Log.w(TAG, "Could not detach the companion TUN descriptor", error)
            forward?.let(::closeCompanionDescriptor)
            return
        }
        val overrides = running.copy(forwardTunFd = forwardFd)
        try {
            MihomoCore.start(store.homeDir.absolutePath, profile, overrides)
            coreOverrides = overrides
            forwardTunToken = token
            CrossProfileVpnSession.reportCoreTun(ready = true, token = token)
        } catch (error: MihomoException) {
            // The native start owns the descriptor even when it reports a config error.
            fail("Could not apply the companion TUN to the VPN kernel", error)
        } catch (error: LinkageError) {
            overrides.forwardTunFd?.let(::closeDetachedFd)
            fail("Could not load the VPN kernel for the companion TUN", error)
        } catch (error: Exception) {
            overrides.forwardTunFd?.let(::closeDetachedFd)
            fail("Could not apply the companion TUN to the VPN kernel", error)
        }
    }

    /**
     * Offers the forwarder TUN with [forwarderToken] at a fixed interval after each success, so a
     * session that reconnects receives the descriptor and its token again. A missing channel and a
     * failed offer back off. A missing Companion VPN session stops the service, so the TUN is withdrawn
     * instead of staying up without a handler.
     */
    private fun startForwarderOfferLoop(tun: ParcelFileDescriptor) {
        val token = forwarderToken ?: return
        offerJob?.cancel()
        offerJob = scope.launch(Dispatchers.IO) {
            var backoff = OFFER_INTERVAL_MS
            val attachment = ForwarderAttachmentWindow(SystemClock.elapsedRealtime(), FORWARDER_ATTACH_TIMEOUT_MS)
            while (isActive) {
                if (!ForwarderBackhaulRegistry.backhaul.isAvailable()) {
                    Log.i(TAG, "stopping the forwarder without a Companion VPN session")
                    stopSelf()
                    return@launch
                }
                if (CrossProfileVpnSession.handlesForwarderAcknowledgment() &&
                    attachment.expired(SystemClock.elapsedRealtime(), CrossProfileVpnSession.forwarderAttached())
                ) {
                    Log.w(TAG, "The Managed core did not attach the Main User TUN")
                    CrossProfileVpnSession.forwarderAttachFailed()
                    stopSelf()
                    return@launch
                }
                val channel = CompanionTunChannelRegistry.channel
                if (channel == null) {
                    delay(backoff)
                    backoff = nextBackoff(backoff, MAX_BACKOFF_MS)
                    continue
                }
                try {
                    channel.offer(tun, token)
                    backoff = OFFER_INTERVAL_MS
                    delay(minOf(OFFER_INTERVAL_MS, FORWARDER_ATTACH_POLL_MS))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not offer the forwarder TUN to the session", error)
                    if (!ForwarderBackhaulRegistry.backhaul.isAvailable()) {
                        Log.i(TAG, "stopping the forwarder without a Companion VPN session")
                        stopSelf()
                        return@launch
                    }
                    delay(backoff)
                    backoff = nextBackoff(backoff, MAX_BACKOFF_MS)
                }
            }
        }
    }

    private fun closeCompanionDescriptor(tun: ParcelFileDescriptor) {
        try {
            tun.close()
        } catch (error: Exception) {
            Log.w(TAG, "Could not close the companion TUN descriptor", error)
        }
    }

    /** Registers the connection owner lookup only while the setting is on. */
    private fun applyFindProcess(enabled: Boolean) {
        if (enabled) {
            if (connectionOwners != null) return
            val owners = ConnectionOwners(this)
            connectionOwners = owners
            MihomoCore.ownerResolver = owners
        } else {
            closeConnectionOwners()
        }
    }

    private fun closeConnectionOwners() {
        val owners = connectionOwners ?: return
        connectionOwners = null
        MihomoCore.ownerResolver = null
        try {
            owners.close()
        } catch (error: Exception) {
            Log.e(TAG, "Could not unregister the package receiver", error)
        }
    }

    private fun startCore(overrides: CoreOverrides, homeDir: String, profile: String) {
        try {
            MihomoCore.start(homeDir, profile, overrides)
            coreOverrides = overrides
        } catch (error: MihomoException) {
            // The native call owns the descriptor even when it reports a config error.
            coreOverrides = overrides
            throw error
        } finally {
            if (coreOverrides == null) {
                closeDetachedFd(overrides.tunFd)
                overrides.forwardTunFd?.let(::closeDetachedFd)
            }
        }
    }

    /** Releases a descriptor that never reached the native start (for example a library load error). */
    private fun closeDetachedFd(fd: Int) {
        try {
            ParcelFileDescriptor.adoptFd(fd).close()
        } catch (error: Exception) {
            Log.e(TAG, "Could not close the detached VPN descriptor", error)
        }
    }

    private fun establishTun(): ParcelFileDescriptor {
        val builder = Builder()
            .setSession("tekit")
            .setMtu(9000)
            .addAddress("172.19.0.1", 30)
            .addAddress("fdfe:dcba:9876::1", 126)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("172.19.0.2")
            .setBlocking(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        // Capture every app; tekit itself is excluded so its rewriter, controller and mihomo
        // sockets do not loop back into the tunnel. Lockdown still applies to every other app.
        try {
            builder.addDisallowedApplication(Endpoints.APP_PACKAGE)
        } catch (error: PackageManager.NameNotFoundException) {
            throw IllegalStateException(
                "cannot exclude ${Endpoints.APP_PACKAGE} from the VPN",
                error,
            )
        }
        return builder.establish() ?: throw IllegalStateException("VPN permission was revoked")
    }

    private suspend fun fail(operation: String, error: Throwable) {
        Log.e(TAG, operation, error)
        tearDown(VpnState.Failed("$operation: ${error.describe()}"))
        stopSelf(latestStartId)
    }

    private suspend fun tearDown(failure: VpnState.Failed? = null) {
        if (VpnProcessMode.current == VpnProcessMode.FORWARDER) {
            tearDownForwarder(failure)
            return
        }
        LocalAdminController.onCheckServed()
        CrossProfileVpnSession.reportCoreTun(ready = false)
        companionPollJob?.cancel()
        companionPollJob = null
        forwardTunToken = null
        coreProfile = null
        if (coreOverrides != null) {
            coreOverrides = null
            try {
                MihomoCore.stop()
            } catch (error: Exception) {
                Log.e(TAG, "Could not stop the VPN kernel", error)
            } catch (error: LinkageError) {
                Log.e(TAG, "Could not stop the VPN kernel", error)
            }
        }
        val server = rewriter
        rewriter = null
        try {
            server?.close()
        } catch (error: Exception) {
            Log.e(TAG, "Could not close the rewriter server", error)
        }
        closeConnectionOwners()
        VpnController.ended(failure)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * Stops the forwarder: the offer loop finishes before the withdrawal so a late offer cannot
     * reinstate the descriptor, then the service releases its own descriptor and ends the state.
     */
    private suspend fun tearDownForwarder(failure: VpnState.Failed?) {
        val job = offerJob
        offerJob = null
        val tun = forwarderTun
        forwarderTun = null
        forwarderToken = null
        var cancelled: CancellationException? = null
        try {
            if (job != null) {
                try {
                    job.cancelAndJoin()
                } catch (error: CancellationException) {
                    cancelled = error
                }
            }
            val channel = CompanionTunChannelRegistry.channel
            if (tun != null && channel != null) {
                try {
                    channel.withdraw()
                } catch (error: CancellationException) {
                    cancelled = error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not withdraw the forwarder TUN", error)
                }
            }
        } finally {
            if (tun != null) closeCompanionDescriptor(tun)
            VpnController.ended(failure)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        cancelled?.let { throw it }
    }

    private fun enterForeground(): Exception? = try {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.vpn_notification_channel),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        null
    } catch (error: Exception) {
        error
    }

    private sealed interface CompanionTunRead {
        data object Absent : CompanionTunRead
        data class Present(val lease: CompanionTunLease) : CompanionTunRead
        data object Unavailable : CompanionTunRead
    }

    private companion object {
        const val TAG = "tekit-vpn"
        const val CHANNEL = "vpn"
        const val NOTIFICATION_ID = 9097
        const val CONTROLLER = "127.0.0.1:9097"
        const val FORWARDER_CONTROLLER = "forwarder"
        const val OFFER_INTERVAL_MS = 5_000L
        const val FORWARDER_ATTACH_POLL_MS = 2_000L
        const val FORWARDER_ATTACH_TIMEOUT_MS = 10_000L
        const val COMPANION_POLL_MS = 2_000L
        const val COMPANION_READ_TIMEOUT_MS = 2_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val HEX = "0123456789abcdef"
        val companionReadInFlight = AtomicBoolean()

        fun randomSecret(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return buildString(bytes.size * 2) {
                for (byte in bytes) {
                    val value = byte.toInt() and 0xff
                    append(HEX[value ushr 4])
                    append(HEX[value and 0x0f])
                }
            }
        }
    }
}
