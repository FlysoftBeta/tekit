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
import android.os.UserManager
import android.util.Log
import app.tekit.mihomo.CoreOverrides
import app.tekit.mihomo.MihomoCore
import app.tekit.mihomo.MihomoException
import app.tekit.mihomo.TailscaleLoginListener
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The device-side VPN: a TUN device, the mihomo kernel and the rewriter that terminates the OEM
 * TLS connections. All work runs on [VpnController.worker]; the App only sends start/stop/reload
 * intents and observes [VpnController].
 */
class TekitVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + VpnController.worker)
    private var rewriter: RewriterServer? = null
    private var coreOverrides: CoreOverrides? = null
    private var connectionOwners: ConnectionOwners? = null
    private var loginListenerRegistered = false
    private var latestStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
                scope.launch { reloadKernel(startId) }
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
            tearDown()
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.launch {
            try {
                tearDown(VpnController.state.value as? VpnState.Failed)
            } finally {
                scope.cancel()
            }
        }
        super.onDestroy()
    }

    private fun bringUp(foregroundError: Exception?) {
        try {
            if (foregroundError != null) throw foregroundError
            if (VpnController.state.value is VpnState.Running) return
            VpnController.starting()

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
            applyFindProcess(config.findProcess)
            MihomoCore.tailscaleLoginListener = TailscaleLoginListener(VpnController::tailscaleLoginChanged)
            loginListenerRegistered = true
            establishTun().use { tun ->
                val overrides = CoreOverrides(
                    tunFd = tun.detachFd(),
                    rewriterPort = rewriterPort,
                    rewriterRules = MihomoRules.render(rules.hostPatterns),
                    controller = CONTROLLER,
                    secret = secret,
                    uiDir = uiDir.absolutePath,
                    findProcess = config.findProcess,
                )
                startCore(overrides, store.homeDir.absolutePath, profile)
            }

            VpnController.running(VpnState.Running(CONTROLLER, secret, rewriterPort))
        } catch (error: Exception) {
            fail("Could not start VPN", error)
        } catch (error: LinkageError) {
            fail("Could not load VPN kernel", error)
        }
    }

    /**
     * Applies the profile on the current TUN descriptor. After a failed apply, the native kernel
     * reports whether it still owns that tunnel.
     */
    private fun reloadKernel(startId: Int) {
        val running = coreOverrides
        if (running == null) {
            VpnController.reloadFailed("VPN is not running")
            return
        }
        VpnController.reloading()
        try {
            val config = VpnStateSource.current()
                ?: throw IllegalStateException("the App has not published VpnConfig")
            val store = ProfileStore(this)
            store.prepare()
            val overrides = running.copy(findProcess = config.findProcess)
            MihomoCore.start(store.homeDir.absolutePath, store.read(), overrides)
            coreOverrides = overrides
            applyFindProcess(config.findProcess)
            VpnController.reloadSucceeded()
            Log.i(TAG, "mihomo profile reloaded")
        } catch (error: MihomoException) {
            val operation = "Could not reload the mihomo profile"
            if (MihomoCore.hasActiveTun(running.tunFd)) {
                Log.e(TAG, operation, error)
                VpnController.reloadFailed("$operation: ${error.describe()}")
            } else {
                fail(operation, error, startId)
            }
        } catch (error: LinkageError) {
            Log.e(TAG, "Could not load the VPN kernel for a reload", error)
            VpnController.reloadFailed("could not load the VPN kernel: ${error.describe()}")
        } catch (error: Exception) {
            Log.e(TAG, "Could not read the mihomo profile for a reload", error)
            VpnController.reloadFailed("could not read the mihomo profile: ${error.describe()}")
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

    private fun fail(operation: String, error: Throwable, startId: Int = latestStartId) {
        Log.e(TAG, operation, error)
        tearDown(VpnState.Failed("$operation: ${error.describe()}"))
        stopSelf(startId)
    }

    private fun tearDown(failure: VpnState.Failed? = null) {
        LocalAdminController.onCheckServed()
        if (loginListenerRegistered) {
            MihomoCore.tailscaleLoginListener = null
            loginListenerRegistered = false
        }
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

    private companion object {
        const val TAG = "tekit-vpn"
        const val CHANNEL = "vpn"
        const val NOTIFICATION_ID = 9097
        const val CONTROLLER = "127.0.0.1:9097"
        const val HEX = "0123456789abcdef"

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
