package app.tekit.ui

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import app.tekit.ManagementStatusActivity
import app.tekit.TekitApplication

/** Applies the same management check before opening or returning to a product window. */
abstract class ManagementGatedActivity : ComponentActivity() {
    internal open val productEntry: ProductUiEntry get() = ProductUiEntry.PRIMARY
    private val authority by lazy { ManagementUiAuthority(this) }
    private var observingOwner = false
    private val ownerChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            checkManagementAccess()
        }
    }

    final override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkManagementAccess()) onProductCreate(savedInstanceState)
    }

    final override fun onStart() {
        super.onStart()
        if (!checkManagementAccess()) return
        ContextCompat.registerReceiver(
            this,
            ownerChanged,
            IntentFilter(DevicePolicyManager.ACTION_PROFILE_OWNER_CHANGED).apply {
                addAction(DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        observingOwner = true
    }

    final override fun onResume() {
        val allowed = checkManagementAccess()
        super.onResume()
        if (allowed) onProductResume()
    }

    final override fun onStop() {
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
        val app = application as TekitApplication
        val sharing = productEntry.checksSharingAuthority
        val access = productEntry.access(
            role = if (sharing) authority.sharingRole() else app.role,
            primaryAllowed = if (sharing) authority::primarySharingAllowed else authority::primaryAllowed,
            mainUserVpnAllowed = if (sharing) authority::mainUserSharingAllowed else authority::mainUserVpnAllowed,
        )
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
