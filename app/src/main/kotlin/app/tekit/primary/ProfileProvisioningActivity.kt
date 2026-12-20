package app.tekit.primary

import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.os.UserManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import app.tekit.R
import app.tekit.UnlockState
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints

class ProfileProvisioningActivity : ComponentActivity() {
    private var waitingForAndroid = false
    private var resultMessage = 0
    private val provisionProfile =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            waitingForAndroid = false
            showResult(
                if (result.resultCode == Activity.RESULT_OK) R.string.profile_provisioning_started
                else R.string.profile_provisioning_cancelled,
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (currentUserId() != Endpoints.USER_ID) {
            finish()
            return
        }
        waitingForAndroid = savedInstanceState?.getBoolean(STATE_WAITING) ?: false
        resultMessage = savedInstanceState?.getInt(STATE_MESSAGE) ?: 0
        if (waitingForAndroid) return
        if (resultMessage != 0) {
            showResult(resultMessage)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.profile_provisioning_title)
            .setMessage(R.string.profile_provisioning_prompt)
            .setPositiveButton(R.string.profile_provisioning_start) { _, _ -> launchProvisioning() }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_WAITING, waitingForAndroid)
        outState.putInt(STATE_MESSAGE, resultMessage)
        super.onSaveInstanceState(outState)
    }

    private fun launchProvisioning() {
        try {
            val request = provisioningIntent()
            if (request == null) {
                showResult(R.string.profile_provisioning_unavailable)
                return
            }
            if (currentUserId() != Endpoints.USER_ID || !UnlockState.isScreenUnlocked(this)) {
                showResult(R.string.profile_provisioning_unavailable)
                return
            }
            waitingForAndroid = true
            provisionProfile.launch(request)
        } catch (failure: RuntimeException) {
            waitingForAndroid = false
            Log.w(TAG, "Could not launch Android work profile provisioning", failure)
            showResult(R.string.profile_provisioning_unavailable)
        }
    }

    private fun provisioningIntent(): Intent? {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_MANAGED_USERS)) return null
        val users = getSystemService(UserManager::class.java) ?: return null
        if (users.userProfiles.singleOrNull() != Process.myUserHandle()) return null
        val policy = getSystemService(DevicePolicyManager::class.java) ?: return null
        val action = DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE
        if (!policy.isProvisioningAllowed(action)) return null

        val request = Intent(action).putExtra(
            DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
            ComponentName(this, PrimaryAdminReceiver::class.java),
        )
        val handler = packageManager.resolveActivity(
            request,
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
        )?.activityInfo ?: return null
        return request.setClassName(handler.packageName, handler.name)
    }

    private fun showResult(message: Int) {
        resultMessage = message
        AlertDialog.Builder(this)
            .setTitle(R.string.profile_provisioning_title)
            .setMessage(message)
            .setPositiveButton(R.string.dialog_ok) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private companion object {
        const val STATE_WAITING = "waitingForAndroid"
        const val STATE_MESSAGE = "resultMessage"
        const val TAG = "ProfileProvisioning"
    }
}
