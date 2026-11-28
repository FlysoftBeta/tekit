package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * After a reboot the App is the only component that can bring the VPN (always-on) and the daemon
 * activation up, because the daemon itself is not a boot service. BOOT_COMPLETED can still arrive
 * before the user unlocks the device, so the startup waits for ACTION_USER_UNLOCKED first.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val unlocked = UnlockState.isUnlocked(context)
        Log.i(TAG, "Received ${intent.action}, userUnlocked=$unlocked")
        if (unlocked) {
            StartupCoordinator.start(context)
        } else {
            UnlockState.runWhenUnlocked(context) { StartupCoordinator.start(it) }
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
