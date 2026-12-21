package app.tekit.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import app.tekit.ManagementAuthority
import app.tekit.ManagementStatusActivity
import app.tekit.RuntimeRole
import app.tekit.TekitApplication

/** Applies the same management check before opening or returning to a product window. */
abstract class ManagementGatedActivity : ComponentActivity() {
    /** Null admits either authorized runtime role. */
    protected open val requiredRole: RuntimeRole? get() = RuntimeRole.PRIMARY

    private val authority by lazy { ManagementAuthority(this) }
    private var stopManagementObservation: (() -> Unit)? = null
    private var closingForManagementAccess = false

    final override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkManagementAccess()) onProductCreate(savedInstanceState)
    }

    final override fun onStart() {
        super.onStart()
        if (isFinishing || closingForManagementAccess) return
        stopManagementObservation = (application as? TekitApplication)?.managementChanges?.observe {
            checkManagementAccess()
        }
        // Cover changes while the activity was stopped.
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

    private fun stopObservingManagementAccess() {
        val stop = stopManagementObservation
        stopManagementObservation = null
        stop?.invoke()
    }
}
