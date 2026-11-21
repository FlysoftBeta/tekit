package app.tekit.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.ServiceCompat
import app.tekit.mihomo.CoreOverrides
import app.tekit.mihomo.MihomoCore
import app.tekit.mihomo.MihomoException
import app.tekit.mitm.ApkFiles
import app.tekit.mitm.BuiltinMitm
import app.tekit.mitm.CertEntry
import app.tekit.mitm.CertSource
import app.tekit.mitm.MitmServer
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class TekitVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + VpnController.worker)
    private var mitmServer: MitmServer? = null
    private var coreOverrides: CoreOverrides? = null
    private var latestStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        return when {
            action == VpnController.ACTION_STOP -> {
                scope.launch {
                    tearDown()
                    stopSelf(startId)
                }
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

    internal fun reloadProfile(homeDir: String, text: String): String? {
        val overrides = checkNotNull(coreOverrides)
        return try {
            MihomoCore.start(homeDir, text, overrides)
            null
        } catch (error: MihomoException) {
            val operation = "Could not reload VPN profile"
            fail(operation, error)
            error.message ?: operation
        }
    }

    private fun bringUp(foregroundError: Exception?) {
        try {
            if (foregroundError != null) throw foregroundError
            if (VpnController.state.value is VpnState.Running) {
                showForegroundNotification(R.string.vpn_notification_running)
                return
            }

            // A preceding teardown may have removed the initial foreground notification.
            showForegroundNotification(R.string.vpn_notification_starting)
            VpnController.starting()

            val uiDir = UiAssets.install(this)
            val config = DeviceConfigStore(this).read()
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "device is not configured")
            val apkDir = DeviceConfigStore.apkDir(this)
            val routes = BuiltinMitm.withApk(
                config.download.host,
                config.download.pathPrefix,
                ApkFiles { md5 -> File(apkDir, "$md5.apk").takeIf { it.isFile } },
            )
            val certs = config.mitm.certs.map { CertEntry(it.hostPattern, CertSource.Pem(it.pem)) }
            val server = MitmServer(routes, certs)
            mitmServer = server
            val mitmPort = server.start()

            val store = ProfileStore(this)
            val profile = store.read()
            val homeDir = store.homeDir.absolutePath
            val rules = MitmRules.render(routes.hostPatterns)
            val secret = ByteArray(16).also(SecureRandom()::nextBytes).toHexString()
            establishTun().use { tun ->
                val core = MihomoCore
                val overrides = CoreOverrides(tun.detachFd(), mitmPort, rules, CONTROLLER, secret, uiDir.absolutePath)
                startCore(core, homeDir, profile, overrides)
            }

            showForegroundNotification(R.string.vpn_notification_running)
            VpnController.running(this, VpnState.Running(CONTROLLER, secret, mitmPort))
        } catch (error: Exception) {
            fail("Could not start VPN", error)
        } catch (error: LinkageError) {
            fail("Could not load VPN kernel", error)
        }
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
        applyAppFilter(builder, VpnSettingsStore(this).read())
        return builder.establish() ?: throw RpcException(ErrorCode.PERMISSION_DENIED, "VPN permission revoked")
    }

    private fun applyAppFilter(builder: Builder, settings: VpnSettings) {
        if (settings.mode != AppFilterMode.ALLOW) builder.addDisallowedApplication(packageName)
        if (settings.mode == AppFilterMode.ALL) return

        var allowed = 0
        for (appPackage in settings.packages.distinct()) {
            try {
                // Some platform versions accept a package name even if it no longer resolves.
                val installedPackage = packageManager.getApplicationInfo(appPackage, 0).packageName
                if (installedPackage == packageName) continue
                if (settings.mode == AppFilterMode.ALLOW) {
                    builder.addAllowedApplication(installedPackage)
                    allowed++
                } else {
                    builder.addDisallowedApplication(installedPackage)
                }
            } catch (error: PackageManager.NameNotFoundException) {
                Log.w(TAG, "Skipping unknown package $appPackage", error)
            }
        }
        if (settings.mode == AppFilterMode.ALLOW && allowed == 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "allow list is empty")
        }
    }

    private fun fail(operation: String, error: Throwable) {
        Log.e(TAG, operation, error)
        tearDown(VpnState.Failed(error.message ?: operation))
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
                getString(R.string.vpn_notification_title),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val content = if (VpnController.state.value is VpnState.Running) {
            R.string.vpn_notification_running
        } else {
            R.string.vpn_notification_starting
        }
        showForegroundNotification(content)
        null
    } catch (error: Exception) {
        error
    }

    private fun showForegroundNotification(content: Int) {
        val stopIntent = Intent(this, TekitVpnService::class.java).setAction(VpnController.ACTION_STOP)
        val stop = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        val action = Notification.Action.Builder(null, getString(R.string.vpn_notification_stop), stop).build()
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.vpn_notification_title))
            .setContentText(getString(content))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(action)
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
