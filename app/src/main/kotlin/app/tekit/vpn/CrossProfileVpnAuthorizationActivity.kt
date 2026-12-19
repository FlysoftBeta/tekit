package app.tekit.vpn

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.ManagementUiAccess
import app.tekit.ui.ManagementUiAuthority
import app.tekit.ui.ProductUiEntry
import app.tekit.R
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Confirms and persists the Main User's cross-profile connection grant. */
class CrossProfileVpnAuthorizationActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.COMPANION_VPN
    private var dialog: AlertDialog? = null
    private var grantAttempt: Job? = null

    override fun onProductCreate(savedInstanceState: Bundle?) = confirmGrant(intent)

    override fun onProductNewIntent(intent: Intent) = confirmGrant(intent)

    private fun confirmGrant(intent: Intent) {
        closeConfirmation()
        val grant = CrossProfileVpnSession.incomingGrant(intent)
        if (grant == null) {
            finish()
            return
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.vpn_grant_title)
            .setMessage(R.string.vpn_grant_message)
            .setPositiveButton(R.string.vpn_grant_continue) { _, _ ->
                if (!checkManagementAccess()) return@setPositiveButton
                val authority = ManagementUiAuthority(applicationContext)
                val denied = AtomicBoolean()
                grantAttempt = lifecycleScope.launch {
                    val connected = CrossProfileVpnSession.acceptGrant(grant) {
                        authority.mainUserVpnAllowed().also { if (!it) denied.set(true) }
                    }
                    if (denied.get()) {
                        closeForManagementAccess(ManagementUiAccess.REINSTALL_COMPANION)
                        return@launch
                    }
                    if (checkManagementAccess() && !connected) {
                        Toast.makeText(
                            this@CrossProfileVpnAuthorizationActivity,
                            R.string.vpn_grant_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    finish()
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onProductAccessLost() = closeConfirmation()

    private fun closeConfirmation() {
        grantAttempt?.cancel()
        grantAttempt = null
        dialog?.dismiss()
        dialog = null
    }

    override fun onDestroy() {
        closeConfirmation()
        super.onDestroy()
    }
}
