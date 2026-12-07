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
import androidx.core.app.ServiceCompat
import app.tekit.mihomo.CoreOverrides
import app.tekit.mihomo.MihomoCore
import app.tekit.mihomo.MihomoException
import app.tekit.mitm.BuiltinMitm
import app.tekit.mitm.CertEntry
import app.tekit.mitm.CertSource
import app.tekit.mitm.MitmServer
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MockToggles
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class TekitVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + VpnController.worker)
    private var mitmServer: MitmServer? = null
    private var coreOverrides: CoreOverrides? = null
    private var connectionOwners: ConnectionOwners? = null
    private var latestStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY can restart the service before the user unlocks the device; the VPN reads
        // the configuration from device-protected storage, but nothing about the product may run
        // before the unlock, so the service declines and StartupCoordinator starts it later.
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
            val uiDir = UiAssets.install(this)
            if (AppStateStore(this).read()?.config == null) {
                throw RpcException(ErrorCode.BAD_REQUEST, "device is not configured")
            }
            if (BuildConfig.DEFAULT_MITM_PEM.isEmpty()) {
                throw RpcException(ErrorCode.INTERNAL, "the compiled MITM certificate is missing")
            }
            val appState = AppStateStore(this)
            val routes = BuiltinMitm.routes(
                mocks = { readConfig(appState)?.mocks ?: MockToggles() },
                mockBody = MockAssets.reader(this),
                managedPackages = { readManagedPackages(appState) },
            )
            val certs = listOf(CertEntry("*." + Endpoints.NETWORK_HOST, CertSource.Pem(BuildConfig.DEFAULT_MITM_PEM)))
            val server = MitmServer(routes, certs, relay = NetworkPassthrough.mitmRelay())
            mitmServer = server
            val mitmPort = server.start()

            val store = ProfileStore(this)
            val profile = store.read()
            val homeDir = store.homeDir.absolutePath
            val rules = MitmRules.render(routes.hostPatterns)
            val secret = ByteArray(16).also(SecureRandom()::nextBytes).toHexString()
            val findProcess = readConfig(appState)?.findProcess ?: false
            applyFindProcess(findProcess)
            establishTun().use { tun ->
                val core = MihomoCore
                val overrides = CoreOverrides(
                    tunFd = tun.detachFd(),
                    mitmProxyPort = mitmPort,
                    mitmRules = rules,
                    controller = CONTROLLER,
                    secret = secret,
                    uiDir = uiDir.absolutePath,
                    findProcess = findProcess,
                )
                startCore(core, homeDir, profile, overrides)
            }

            VpnController.running(VpnState.Running(CONTROLLER, secret, mitmPort))
        } catch (error: Exception) {
            fail("Could not start VPN", error)
        } catch (error: LinkageError) {
            fail("Could not load VPN kernel", error)
        }
    }

    /** Re-reads the configuration for the mock toggles; the routes are otherwise fixed at start. */
    private fun readConfig(appState: AppStateStore): app.tekit.protocol.AppConfig? = try {
        appState.read()?.config
    } catch (error: IllegalStateException) {
        Log.w(TAG, "Could not read the device config for the mock toggles", error)
        null
    }

    /** The packages the OEM launcher must hide; pending installs are added before they finish. */
    private fun readManagedPackages(appState: AppStateStore): List<String> = try {
        appState.read()?.managedApps.orEmpty() + PendingInstalls.snapshot()
    } catch (error: IllegalStateException) {
        Log.w(TAG, "Could not read the managed app list for getHidingApps", error)
        PendingInstalls.snapshot()
    }

    /**
     * Applies a new profile and the current process-lookup setting to the running kernel. The TUN
     * descriptor, controller, secret and MITM port stay unchanged, so the VPN interface never goes
     * down and metacubexd keeps its API endpoint.
     */
    private fun reloadKernel() {
        val running = coreOverrides
        if (running == null) {
            VpnController.reloadFailed("VPN is not running")
            return
        }
        VpnController.reloading()
        try {
            val findProcess = readConfig(AppStateStore(this))?.findProcess ?: false
            val overrides = running.copy(findProcess = findProcess)
            val store = ProfileStore(this)
            val profile = store.read()
            applyFindProcess(findProcess)
            MihomoCore.start(store.homeDir.absolutePath, profile, overrides)
            coreOverrides = overrides
            VpnController.reloadSucceeded()
            Log.i(TAG, "mihomo profile reloaded")
        } catch (error: MihomoException) {
            Log.e(TAG, "Could not reload the mihomo profile", error)
            VpnController.reloadFailed("could not reload the mihomo profile: ${error.describe()}")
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
        val current = connectionOwners
        if (enabled && current == null) {
            val owners = ConnectionOwners(this)
            connectionOwners = owners
            MihomoCore.ownerResolver = owners
        } else if (!enabled && current != null) {
            closeConnectionOwners()
        }
    }

    private fun closeConnectionOwners() {
        val owners = connectionOwners ?: return
        connectionOwners = null
        MihomoCore.ownerResolver = null
        owners.close()
    }

    private fun startCore(core: MihomoCore, homeDir: String, profile: String, overrides: CoreOverrides) {
        try {
            core.start(homeDir, profile, overrides)
            coreOverrides = overrides
        } catch (error: MihomoException) {
            // The native call owns the descriptor even when it reports a config error.
            coreOverrides = overrides
            throw error
        } finally {
            if (coreOverrides == null) {
                try {
                    ParcelFileDescriptor.adoptFd(overrides.tunFd).close()
                } catch (error: Exception) {
                    Log.e(TAG, "Could not close detached VPN descriptor", error)
                }
            }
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
        applyAppFilter(builder)
        return builder.establish() ?: throw RpcException(ErrorCode.PERMISSION_DENIED, "VPN permission revoked")
    }

    private fun applyAppFilter(builder: Builder) {
        // Capture every app. tekit itself is excluded so its server/MITM sockets do not loop
        // back into the tunnel; lockdown still applies to all other apps.
        try {
            builder.addDisallowedApplication(packageName)
        } catch (error: PackageManager.NameNotFoundException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "cannot exclude $packageName from the VPN", error)
        }
    }

    private fun fail(operation: String, error: Throwable) {
        Log.e(TAG, operation, error)
        tearDown(VpnState.Failed("$operation: ${error.describe()}"))
        stopSelf(latestStartId)
    }

    private fun tearDown(failure: VpnState.Failed? = null) {
        if (coreOverrides != null) {
            coreOverrides = null
            try {
                MihomoCore.stop()
            } catch (error: Exception) {
                Log.e(TAG, "Could not stop VPN kernel", error)
            } catch (error: LinkageError) {
                Log.e(TAG, "Could not stop VPN kernel", error)
            }
        }
        closeConnectionOwners()
        val server = mitmServer
        mitmServer = null
        try {
            server?.close()
        } catch (error: Exception) {
            Log.e(TAG, "Could not close MITM server", error)
        } finally {
            VpnController.ended(failure)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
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
        showForegroundNotification()
        null
    } catch (error: Exception) {
        error
    }

    /** A foreground service needs a notification, but the product shows no VPN UI. */
    private fun showForegroundNotification() {
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    private companion object {
        const val TAG = "tekit-vpn"
        const val CHANNEL = "vpn"
        const val NOTIFICATION_ID = 9097
        const val CONTROLLER = "127.0.0.1:9097"
    }
}
