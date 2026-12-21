package app.tekit

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import app.tekit.protocol.Endpoints

/** Delivers Android change hints on the main thread for the lifetime of the App process. */
internal class ManagementChanges(
    private val registerOwner: (() -> Unit) -> (() -> Unit),
    private val registerProfilePointer: (() -> Unit) -> Unit,
    private val reportFailure: (String, RuntimeException) -> Unit,
) {
    constructor(application: Application) : this(
        registerOwner = register@ { onChanged ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onChanged()
            }
            ContextCompat.registerReceiver(
                application,
                receiver,
                IntentFilter(DevicePolicyManager.ACTION_PROFILE_OWNER_CHANGED).apply {
                    addAction(DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED)
                },
                ContextCompat.RECEIVER_EXPORTED,
            )
            return@register { application.unregisterReceiver(receiver) }
        },
        registerProfilePointer = { onChanged ->
            if (currentUserId() != Endpoints.USER_ID) {
                val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) = onChanged()
                }
                application.contentResolver.registerContentObserver(ManagedProfilePointer.uri, false, observer)
            }
        },
        reportFailure = { message, failure -> Log.w("ManagementChanges", message, failure) },
    )

    private var startAttempted = false
    private var processListener: (() -> Unit)? = null
    private val listeners = mutableMapOf<Any, () -> Unit>()

    /** Registers the platform observers before the application resolves its startup role. */
    @MainThread
    fun start(onChanged: () -> Unit): Boolean {
        check(!startAttempted)
        startAttempted = true
        var unregisterOwner: (() -> Unit)? = null
        try {
            unregisterOwner = registerOwner(::notifyChanged)
            registerProfilePointer(::notifyChanged)
        } catch (failure: RuntimeException) {
            try {
                unregisterOwner?.invoke()
            } catch (cleanupFailure: RuntimeException) {
                reportFailure("Could not unregister the management owner receiver", cleanupFailure)
            }
            reportFailure("Could not start observing Android management changes", failure)
            return false
        }
        processListener = onChanged
        return true
    }

    /** Subscribes to future changes and returns a main-thread unsubscribe callback. */
    @MainThread
    fun observe(onChanged: () -> Unit): () -> Unit {
        checkNotNull(processListener)
        val subscription = Any()
        listeners[subscription] = onChanged
        return { listeners.remove(subscription) }
    }

    private fun notifyChanged() {
        val process = processListener ?: return
        notifyListener(process)
        for (subscription in listeners.keys.toList()) {
            listeners[subscription]?.let(::notifyListener)
        }
    }

    private fun notifyListener(listener: () -> Unit) {
        try {
            listener()
        } catch (failure: RuntimeException) {
            reportFailure("Could not handle a management change", failure)
        }
    }
}
