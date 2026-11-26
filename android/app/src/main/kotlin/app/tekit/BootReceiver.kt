package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * After a reboot the App is the only component that can bring the VPN (always-on) and the daemon
 * activation up, because the daemon itself is not a boot service.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        StartupCoordinator.start(context)
    }
}
