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
    internal open val productEntry: ProductUiEntry get() = ProductUiEntry.PRIMARY
    private val authority by lazy { ManagementAuthority(this) }
    private var observingOwner = false
    private var observingPointer = false
    private val ownerChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            checkManagementAccess()
        }
    }
    private val pointerChanged = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (observingPointer) checkManagementAccess()
        }
    }

    final override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkManagementAccess()) onProductCreate(savedInstanceState)
    }

    final override fun onStart() {
        super.onStart()
        if (isFinishing) return
        ContextCompat.registerReceiver(
            this,
            ownerChanged,
            IntentFilter(DevicePolicyManager.ACTION_PROFILE_OWNER_CHANGED).apply {
                addAction(DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        observingOwner = true
        if (currentUserId() != Endpoints.USER_ID) {
            contentResolver.registerContentObserver(ManagedProfilePointer.uri, false, pointerChanged)
            observingPointer = true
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
        if (observingPointer) {
            contentResolver.unregisterContentObserver(pointerChanged)
            observingPointer = false
        }
        if (observingOwner) {
            unregisterReceiver(ownerChanged)
            observingOwner = false
        }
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
        if (isFinishing) return false
        val entry = productEntry
        val userId = currentUserId()
        val access = entry.access(userId) {
            when (entry) {
                ProductUiEntry.STATUS_SHARING, ProductUiEntry.STATUS_SHARING_RECEIVER ->
                    if (userId == Endpoints.USER_ID) authority.companionSharingAllowed()
                    else authority.isCurrentProfileSelected() && authority.primarySharingAllowed()
                else -> when ((application as TekitApplication).role) {
                    RuntimeRole.PRIMARY -> authority.primaryAllowed()
                    RuntimeRole.COMPANION -> authority.companionAllowed()
                    RuntimeRole.UNSUPPORTED -> false
                }
            }
        }
        if (access == ManagementUiAccess.ALLOWED) return true
        closeForManagementAccess(access)
        return false
    }

    internal fun closeForManagementAccess(access: ManagementUiAccess) {
        if (isFinishing) return
        window.decorView.visibility = View.INVISIBLE
        onProductAccessLost()
        if (access != ManagementUiAccess.CLOSE) {
            ManagementStatusActivity.open(this, companion = access == ManagementUiAccess.REINSTALL_COMPANION)
        }
        finish()
    }
}
