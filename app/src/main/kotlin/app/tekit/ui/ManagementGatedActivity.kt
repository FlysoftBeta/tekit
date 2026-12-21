package app.tekit.ui

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import app.tekit.ManagedProfilePointer
import app.tekit.ManagementAuthority
import app.tekit.ManagementStatusActivity
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints

/** Applies the same management check before opening or returning to a product window. */
abstract class ManagementGatedActivity : ComponentActivity() {
    /** Null admits either authorized runtime role. */
    protected open val requiredRole: RuntimeRole? get() = RuntimeRole.PRIMARY

    private val authority by lazy { ManagementAuthority(this) }
    private var unregisterManagementObservers: (() -> Unit)? = null
    private var closingForManagementAccess = false

    final override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkManagementAccess()) onProductCreate(savedInstanceState)
    }

    final override fun onStart() {
        super.onStart()
        if (isFinishing || closingForManagementAccess) return
        unregisterManagementObservers = try {
            observeManagementUiAccess(
                onChanged = { checkManagementAccess() },
                registerOwner = ::registerOwnerObserver,
                registerPointer = if (currentUserId() != Endpoints.USER_ID) ::registerPointerObserver else null,
                onCleanupFailure = { Log.w(TAG, "Could not unregister a management UI observer", it) },
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not register management UI observers", failure)
            closeForManagementAccess(ManagementUiAccess.REINSTALL)
            return
        }
        // Recheck after registration to cover changes while the activity was stopped.
        checkManagementAccess()
    }

    final override fun onResume() {
        val allowed = checkManagementAccess()
        super.onResume()
        if (allowed) onProductResume()
    }

    final override fun onStop() {
        stopObservingManagementAccess()
        super.onStop()
    }

    final override fun onNewIntent(intent: Intent) {
        if (!checkManagementAccess()) return
        super.onNewIntent(intent)
        setIntent(intent)
        onProductNewIntent(intent)
    }

    final override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) checkManagementAccess()
    }

    protected abstract fun onProductCreate(savedInstanceState: Bundle?)
    protected open fun onProductResume() = Unit
    protected open fun onProductNewIntent(intent: Intent) = Unit
    protected open fun onProductAccessLost() = Unit

    protected fun checkManagementAccess(): Boolean {
        if (isFinishing || closingForManagementAccess) return false
        val processRole = (application as? TekitApplication)?.role ?: RuntimeRole.UNSUPPORTED
        val access = managementUiAccess(requiredRole, processRole) {
            authority.resolveRole()
        }
        if (access == ManagementUiAccess.ALLOWED) return true
        closeForManagementAccess(access)
        return false
    }

    private fun closeForManagementAccess(access: ManagementUiAccess) {
        if (isFinishing || closingForManagementAccess) return
        closingForManagementAccess = true
        window.decorView.visibility = View.INVISIBLE
        stopObservingManagementAccess()
        onProductAccessLost()
        if (access == ManagementUiAccess.REINSTALL) {
            ManagementStatusActivity.open(this)
        }
        finish()
    }

    private fun registerOwnerObserver(onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onChanged()
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(DevicePolicyManager.ACTION_PROFILE_OWNER_CHANGED).apply {
                addAction(DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        return { unregisterReceiver(receiver) }
    }

    private fun registerPointerObserver(onChanged: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChanged()
        }
        contentResolver.registerContentObserver(ManagedProfilePointer.uri, false, observer)
        return { contentResolver.unregisterContentObserver(observer) }
    }

    private fun stopObservingManagementAccess() {
        val unregister = unregisterManagementObservers
        unregisterManagementObservers = null
        unregister?.invoke()
    }

    private companion object {
        const val TAG = "ManagementGatedActivity"
    }
}
