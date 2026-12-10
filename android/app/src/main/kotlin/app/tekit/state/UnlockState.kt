package app.tekit.state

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
 * the user to unlock.
 *
 * Several independent tracks wait on the same unlock edge (the VPN bring-up and the activation
 * monitor), so a single receiver is registered per boot and every queued action runs when it fires.
 */
internal object UnlockState {
    private const val TAG = "UnlockState"

    private val lock = Any()
    private val waits = mutableMapOf<String, Wait>()

    private class Wait(val receiver: BroadcastReceiver, val actions: MutableList<(Context) -> Unit>)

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
        val receiver = synchronized(lock) {
            val existing = waits[broadcast]
            if (existing != null) {
                existing.actions.add(action)
                return
            }
            val fresh = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    if (intent.action == broadcast) fire(application, broadcast, this)
                }
            }
            waits[broadcast] = Wait(fresh, mutableListOf(action))
            fresh
        }
        try {
            ContextCompat.registerReceiver(
                application,
                receiver,
                IntentFilter(broadcast),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (failure: RuntimeException) {
            synchronized(lock) { waits.remove(broadcast) }
            Log.e(TAG, "Could not register the $broadcast receiver", failure)
            return
        }
        // The broadcast may have been sent between the first check and the registration.
        if (ready(application)) fire(application, broadcast, receiver)
        else Log.i(TAG, "Waiting for $broadcast before starting")
    }

    /** Drains and runs the queued actions once, when [receiver] is still the registered one. */
    private fun fire(context: Context, broadcast: String, receiver: BroadcastReceiver) {
        val actions = synchronized(lock) {
            val wait = waits[broadcast] ?: return
            if (wait.receiver !== receiver) return
            waits.remove(broadcast)
            wait.actions
        }
        try {
            context.unregisterReceiver(receiver)
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "The $broadcast receiver was not registered", failure)
        }
        Log.i(TAG, "$broadcast ready; running ${actions.size} deferred startup action(s)")
        actions.forEach { it(context) }
    }
}
