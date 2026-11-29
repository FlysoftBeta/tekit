package app.tekit

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Watches the OEM login provider for a user switch. The App never reads the provider itself:
 * teksystemd owns the login state and the App pulls it fresh through the RPC after [changes] fires.
 *
 * The provider's data lives in credential-encrypted storage, so the owner starts watching only
 * after the user unlocked the device.
 */
internal object IflyLoginObserver {
    private const val TAG = "IflyLoginObserver"

    private val mutableChanges = MutableStateFlow(0L)

    /** Bumped for every provider change; a consumer skips the initial value. */
    val changes: StateFlow<Long> = mutableChanges.asStateFlow()

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            mutableChanges.update { it + 1 }
        }
    }

    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        try {
            context.applicationContext.contentResolver.registerContentObserver(
                Uri.parse(Endpoints.IFLYLOGIN_URI),
                true,
                observer,
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not watch ${Endpoints.IFLYLOGIN_URI}", failure)
            return
        }
        Log.i(TAG, "Watching ${Endpoints.IFLYLOGIN_URI}")
    }
}
