package app.tekit.sharing

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import app.tekit.R
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.ProductUiEntry
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lets the Companion accept the read grant carried by Android's profile forwarder. */
class ProfileStatusAuthorizationActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.STATUS_SHARING_CONSENT
    private val approvalModel: ProfileStatusApprovalViewModel by viewModels()
    private var dialog: AlertDialog? = null
    private var validating: Job? = null

    override fun onProductCreate(savedInstanceState: Bundle?) {
        approvalModel.approval?.let { approval ->
            lifecycleScope.launch {
                val accepted = approval.await()
                lifecycle.withResumed { showApprovalResult(accepted) }
            }
            return
        }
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
                val approval = approvalModel.approve { stillApproving ->
                    sharing.acceptGrant(request, caller, stillApproving)
                }
                lifecycleScope.launch { showApprovalResult(approval.await()) }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun showApprovalResult(accepted: Boolean) {
        if (isChangingConfigurations || !checkManagementAccess()) return
        if (accepted) {
            setResult(Activity.RESULT_OK)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                startActivity(ProfileStatusSharingActivity.intent(this))
            }
        } else {
            Toast.makeText(this, R.string.status_sharing_pair_failed, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    override fun onProductAccessLost() {
        approvalModel.cancelApproval()
        dialog?.dismiss()
        validating?.cancel()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }
}

internal class ProfileStatusApprovalViewModel : ViewModel() {
    var approval: Deferred<Boolean>? = null
        private set

    fun approve(accept: (() -> Boolean) -> Boolean): Deferred<Boolean> =
        approval ?: viewModelScope.async(Dispatchers.IO) { accept { isActive } }.also { approval = it }

    fun cancelApproval() {
        approval?.cancel()
    }
}
