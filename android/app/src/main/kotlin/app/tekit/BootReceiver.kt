package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.tekit.state.ActivationMonitor
import app.tekit.state.StartupCoordinator

/**
 * After a reboot the App is the only component that can bring the VPN (always-on) and the daemon
 * activation up, because the daemon itself is not a boot service. This receiver exists so the system
 * starts the App process at boot; [TekitApplication.onCreate] then arms both background tracks, each
 * of which gates on ACTION_USER_UNLOCKED itself. The calls here are a defensive re-arm and are
 * idempotent.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "Received ${intent.action}")
        StartupCoordinator.start(context)
        ActivationMonitor.start(context)
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
