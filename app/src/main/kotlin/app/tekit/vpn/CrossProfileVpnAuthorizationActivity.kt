package app.tekit.vpn

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.ManagementUiAccess
import app.tekit.ui.ProductUiEntry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Accepts the cross-profile connection grant handed off by Primary. */
class CrossProfileVpnAuthorizationActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.COMPANION_VPN
    private var grantAttempt: Job? = null

    override fun onProductCreate(savedInstanceState: Bundle?) = acceptGrant(intent)

    override fun onProductNewIntent(intent: Intent) = acceptGrant(intent)

    private fun acceptGrant(intent: Intent) {
        cancelGrantAttempt()
        val grant = CrossProfileVpnSession.incomingGrant(intent)
        if (grant == null) {
            finish()
            return
        }
        val authority = ManagementAuthority(applicationContext)
        val denied = AtomicBoolean()
        grantAttempt = lifecycleScope.launch {
            val connected = CrossProfileVpnSession.acceptGrant(grant) {
                authority.mainUserVpnAllowed().also { if (!it) denied.set(true) }
            }
            if (denied.get()) {
                closeForManagementAccess(ManagementUiAccess.REINSTALL_COMPANION)
                return@launch
            }
            if (!checkManagementAccess()) return@launch
            if (!connected) {
                Toast.makeText(this@CrossProfileVpnAuthorizationActivity, R.string.vpn_grant_failed, Toast.LENGTH_LONG)
                    .show()
            }
            finish()
        }
    }

    override fun onProductAccessLost() = cancelGrantAttempt()

    private fun cancelGrantAttempt() {
        grantAttempt?.cancel()
        grantAttempt = null
    }

    override fun onDestroy() {
        cancelGrantAttempt()
        super.onDestroy()
    }
}
