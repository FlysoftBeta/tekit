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
 * re-arm for a process that was already alive, and they are idempotent.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!AppIdentity.isMain(context)) return
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                RuntimeService.ensureStarted(context)
                return
            }
            Intent.ACTION_BOOT_COMPLETED -> RuntimeService.ensureStarted(context)
            else -> return
        }
        Log.i(TAG, "received ${intent.action}")
        val application = context.applicationContext as TekitApplication
        if (!application.runtime.configLoaded || application.runtime.state.notHydrated) {
            Log.i(TAG, "startup is blocked until hydration completes")
            return
        }
        StartupCoordinator.start(context, application.runtime)
        ActivationController.autoActivate()
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
