package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the App process after a reboot.
 *
 * tekit-daemon is not a boot service, and the VPN service dies with the reboot, so the App is the
 * only component that can bring both back. The receiver exists so the system starts the App
 * process; [TekitApplication.onCreate] then arms the startup track. The calls here are a defensive
 * re-arm for a process that was already alive, and they are idempotent. The direct daemon activation
 * is Console-only, so no non-Console process launches a target=0 daemon from boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "received ${intent.action}")
        val application = context.applicationContext as TekitApplication
        StartupCoordinator.start(context, application.runtime)
        if (application.role == RuntimeRole.CONSOLE) {
            ActivationController.autoActivate()
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
