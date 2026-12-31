package app.tekit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/** Gives the Main App process foreground priority independently of its VPN. */
class RuntimeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!AppIdentity.isMain(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (foreground) return START_STICKY

        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.runtime_notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val openSettings = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(getString(R.string.runtime_notification_title))
            .setContentIntent(openSettings)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (failure: IllegalStateException) {
            Log.w(TAG, "Could not enter foreground", failure)
            stopSelf(startId)
            return START_NOT_STICKY
        } catch (failure: SecurityException) {
            Log.w(TAG, "Could not enter foreground", failure)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        foreground = true
        return START_STICKY
    }

    override fun onDestroy() {
        foreground = false
        super.onDestroy()
    }

    internal companion object {
        private const val TAG = "tekit-runtime"
        private const val CHANNEL = "tekit_runtime"
        private const val NOTIFICATION_ID = 0x544B5254
        private var foreground = false

        /** Starts the service on the main thread when Android permits a foreground launch. */
        fun ensureStarted(context: Context) {
            if (foreground) return
            try {
                context.startForegroundService(Intent(context, RuntimeService::class.java))
            } catch (failure: IllegalStateException) {
                Log.w(TAG, "Could not start foreground service", failure)
            } catch (failure: SecurityException) {
                Log.w(TAG, "Could not start foreground service", failure)
            }
        }
    }
}
