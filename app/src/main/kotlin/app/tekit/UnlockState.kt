package app.tekit

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.protocol.describe
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The unlock gate of the App process.
 *
 * tekit is direct-boot aware, so a component can run while credential-encrypted storage is still
 * unavailable. Background bring-up (the VPN and the daemon activation) waits for
 * `ACTION_USER_UNLOCKED` once and then runs the deferred work.
 *
 * That storage is unlocked before the lock screen is gone, and at boot without any user action when
 * the device has no credential. Work that drives the screen checks [isScreenUnlocked] instead.
 */
internal object UnlockState {
    private const val TAG = "UnlockState"

    /** Whether the user unlocked the device and credential-encrypted storage is available. */
    fun isUserUnlocked(context: Context): Boolean = try {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Could not check credential storage availability", failure)
        false
    }

    /** Whether [isUserUnlocked] holds and the lock screen, secure or not, is dismissed. */
    fun isScreenUnlocked(context: Context): Boolean = try {
        isUserUnlocked(context) &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Could not check the lock screen", failure)
        false
    }

    /**
     * Runs [action] now when the user is already unlocked, otherwise once on
     * `ACTION_USER_UNLOCKED`. The receiver is unregistered after firing, and the action runs at
     * most once.
     */
    fun runWhenUnlocked(context: Context, action: (Context) -> Unit) {
        val application = context.applicationContext
        if (isUserUnlocked(application)) {
            action(application)
            return
        }
        val fired = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_UNLOCKED) {
                    fire(application, this, fired, action)
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                application,
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not register the unlock receiver: ${failure.describe()}", failure)
            return
        }
        // The broadcast may have arrived between the first check and the registration.
        if (isUserUnlocked(application)) {
            fire(application, receiver, fired, action)
        }
    }

    private fun fire(
        context: Context,
        receiver: BroadcastReceiver,
        fired: AtomicBoolean,
        action: (Context) -> Unit,
    ) {
        if (!fired.compareAndSet(false, true)) return
        try {
            context.unregisterReceiver(receiver)
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "the unlock receiver was not registered: ${failure.describe()}")
        }
        Log.i(TAG, "the user unlocked; running the deferred startup")
        action(context)
    }
}
