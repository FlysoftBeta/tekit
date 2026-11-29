package app.tekit

import android.app.KeyguardManager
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
 * the user to unlock. Driving another App's UI additionally needs the lock screen to be gone: a
 * device without a credential unlocks the user at boot while the swipe lock screen still covers
 * every activity started behind it.
 *
 * Each wait is keyed by its broadcast and registered at most once; every caller of the same wait
 * runs the same startup step, so a second request while one is pending is dropped.
 */
internal object UnlockState {
    private const val TAG = "UnlockState"

    private val lock = Any()
    private val pending = mutableMapOf<String, BroadcastReceiver>()

    fun isUnlocked(context: Context): Boolean =
        context.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    /** True when the user is unlocked and no lock screen is showing. */
    fun isKeyguardDismissed(context: Context): Boolean =
        isUnlocked(context) &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true

    /** Runs [action] now when the user is already unlocked, otherwise on ACTION_USER_UNLOCKED. */
    fun runWhenUnlocked(context: Context, action: (Context) -> Unit) {
        runWhen(context, Intent.ACTION_USER_UNLOCKED, ::isUnlocked, action)
    }

    /** Runs [action] now when no lock screen is showing, otherwise on ACTION_USER_PRESENT. */
    fun runWhenKeyguardDismissed(context: Context, action: (Context) -> Unit) {
        runWhen(context, Intent.ACTION_USER_PRESENT, ::isKeyguardDismissed, action)
    }

    private fun runWhen(
        context: Context,
        broadcast: String,
        ready: (Context) -> Boolean,
        action: (Context) -> Unit,
    ) {
        val application = context.applicationContext
        if (ready(application)) {
            action(application)
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (intent.action != broadcast) return
                if (!unregister(application, broadcast, this)) return
                Log.i(TAG, "$broadcast received, running the deferred startup")
                action(application)
            }
        }
        synchronized(lock) {
            if (broadcast in pending) return
            pending[broadcast] = receiver
            try {
                ContextCompat.registerReceiver(
                    application,
                    receiver,
                    IntentFilter(broadcast),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            } catch (failure: RuntimeException) {
                pending.remove(broadcast)
                Log.e(TAG, "Could not register the $broadcast receiver", failure)
                return
            }
        }
        // The broadcast may have been sent between the first check and the registration.
        if (ready(application) && unregister(application, broadcast, receiver)) {
            action(application)
            return
        }
        Log.i(TAG, "Waiting for $broadcast before starting")
    }

    /** Removes [receiver] when it is still the pending one; false when another path already did. */
    private fun unregister(context: Context, broadcast: String, receiver: BroadcastReceiver): Boolean {
        synchronized(lock) {
            if (pending[broadcast] !== receiver) return false
            pending.remove(broadcast)
        }
        try {
            context.unregisterReceiver(receiver)
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "The $broadcast receiver was not registered", failure)
        }
        return true
    }
}
