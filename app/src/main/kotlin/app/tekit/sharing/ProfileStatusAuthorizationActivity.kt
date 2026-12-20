package app.tekit.sharing

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import app.tekit.R
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.ProductUiEntry
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Lets the Companion accept the read grant carried by Android's profile forwarder. */
class ProfileStatusAuthorizationActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.STATUS_SHARING_RECEIVER
    private val grantModel: ProfileStatusGrantViewModel by viewModels()

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val sharing = CompanionStatusSharing(applicationContext)
        val request = intent
        val caller = callingActivity
        val acceptance = grantModel.accept { stillAccepting ->
            sharing.acceptGrant(request, caller, stillAccepting)
        }
        lifecycleScope.launch {
            val result = acceptance.await()
            lifecycle.withResumed { showGrantResult(result) }
        }
    }

    private fun showGrantResult(result: StatusGrantAcceptance) {
        if (isChangingConfigurations || !checkManagementAccess()) return
        when (result) {
            StatusGrantAcceptance.Accepted -> {
                setResult(Activity.RESULT_OK)
                if (!intent.getBooleanExtra(EXTRA_CONNECT_COMPANION, false)) {
                    startActivity(ProfileStatusSharingActivity.intent(this))
                }
            }
            StatusGrantAcceptance.Failed -> {
                Toast.makeText(this, R.string.status_sharing_pair_failed, Toast.LENGTH_LONG).show()
            }
            StatusGrantAcceptance.Rejected -> Unit
        }
        finish()
    }

    override fun onProductAccessLost() {
        grantModel.cancelAcceptance()
    }
}

internal class ProfileStatusGrantViewModel : ViewModel() {
    private var acceptance: Deferred<StatusGrantAcceptance>? = null

    fun accept(acceptGrant: (() -> Boolean) -> StatusGrantAcceptance): Deferred<StatusGrantAcceptance> =
        acceptance ?: viewModelScope.async(Dispatchers.IO) { acceptGrant { isActive } }.also { acceptance = it }

    fun cancelAcceptance() {
        acceptance?.cancel()
    }
}
