package app.tekit.sharing

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.tekit.R
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.ProductUiEntry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lets the Companion accept the read grant carried by Android's profile forwarder. */
class ProfileStatusAuthorizationActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.STATUS_SHARING_CONSENT
    private var dialog: AlertDialog? = null
    private var validating: Job? = null
    private var accepting: Job? = null
    private val approvalActive = AtomicBoolean(false)

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val sharing = ProfileStatusSharing(applicationContext)
        val request = intent
        val caller = callingActivity
        validating = lifecycleScope.launch {
            val valid = withContext(Dispatchers.IO) { sharing.incomingGrant(request, caller) != null }
            if (!checkManagementAccess()) return@launch
            if (valid) showConfirmation(sharing) else finish()
        }
    }

    private fun showConfirmation(sharing: ProfileStatusSharing) {
        val request = intent
        val caller = callingActivity
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.status_sharing_receive)
            .setMessage(R.string.status_sharing_receive_explanation)
            .setPositiveButton(R.string.status_sharing_receive_action) { _, _ ->
                if (!checkManagementAccess()) return@setPositiveButton
                approvalActive.set(true)
                accepting = lifecycleScope.launch {
                    val accepted = withContext(Dispatchers.IO) {
                        sharing.acceptGrant(request, caller, approvalActive::get)
                    }
                    if (!checkManagementAccess()) return@launch
                    if (accepted) {
                        setResult(Activity.RESULT_OK)
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            startActivity(ProfileStatusSharingActivity.intent(this@ProfileStatusAuthorizationActivity))
                        }
                    } else {
                        Toast.makeText(this@ProfileStatusAuthorizationActivity, R.string.status_sharing_pair_failed, Toast.LENGTH_LONG)
                            .show()
                    }
                    finish()
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onProductAccessLost() {
        approvalActive.set(false)
        dialog?.dismiss()
        validating?.cancel()
        accepting?.cancel()
    }

    override fun onDestroy() {
        onProductAccessLost()
        super.onDestroy()
    }
}
