package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the App process after a reboot.
 *
 * [TekitApplication.onCreate] arms startup for the current role.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "received ${intent.action}")
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
