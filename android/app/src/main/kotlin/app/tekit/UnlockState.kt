package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * tekit is direct-boot aware, so components can run while credential-encrypted storage is still
 * unavailable. Activation, VPN startup and every other flow that touches CE storage must wait for
 * the user to unlock; [runWhenUnlocked] bridges that wait exactly once.
 */
internal object UnlockState {
    private const val TAG = "UnlockState"

    private val lock = Any()
    private var unlockReceiver: BroadcastReceiver? = null

    fun isUnlocked(context: Context): Boolean =
        context.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    /** Runs [action] now when the user is already unlocked, otherwise on ACTION_USER_UNLOCKED. */
    fun runWhenUnlocked(context: Context, action: (Context) -> Unit) {
        val application = context.applicationContext
        if (isUnlocked(application)) {
            action(application)
            return
        }
        synchronized(lock) {
            if (unlockReceiver != null) return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                    Log.i(TAG, "ACTION_USER_UNLOCKED received, running the deferred startup")
                    unregister(application)
                    action(application)
                }
            }
            unlockReceiver = receiver
            try {
                ContextCompat.registerReceiver(
                    application,
                    receiver,
                    IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            } catch (failure: RuntimeException) {
                unlockReceiver = null
                Log.e(TAG, "Could not register the user-unlocked receiver", failure)
                return
            }
        }
        Log.i(TAG, "Waiting for ACTION_USER_UNLOCKED before starting")
    }

    private fun unregister(context: Context) {
        synchronized(lock) {
            val receiver = unlockReceiver ?: return
            unlockReceiver = null
            try {
                context.unregisterReceiver(receiver)
            } catch (failure: IllegalArgumentException) {
                Log.w(TAG, "The user-unlocked receiver was not registered", failure)
            }
        }
    }
}
