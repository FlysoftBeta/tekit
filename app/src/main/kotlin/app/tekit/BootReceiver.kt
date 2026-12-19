package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the App process after a reboot.
 *
 * Android starts the App process and [TekitApplication.onCreate] arms the startup tracks. The
 * receiver idempotently ensures those tracks are armed when the App process is already running.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "received ${intent.action}")
        val application = context.applicationContext as TekitApplication
        StartupCoordinator.start(context, application.runtime)
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
