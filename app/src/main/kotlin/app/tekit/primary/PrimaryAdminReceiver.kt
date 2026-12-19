package app.tekit.primary

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

class PrimaryAdminReceiver : DeviceAdminReceiver() {
    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        val policy = getManager(context)
        val admin = getWho(context)
        try {
            if (!policy.isProfileOwnerApp(context.packageName) ||
                !policy.isAdminActive(admin) ||
                !policy.isManagedProfile(admin)
            ) {
                Log.w(TAG, "Provisioned profile does not have the expected tekit administrator")
                return
            }
            policy.setProfileEnabled(admin)
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, ProfileProvisioningActivity::class.java),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        } catch (failure: RuntimeException) {
            Log.e(TAG, "Could not finish Android work profile provisioning", failure)
        }
    }

    private companion object {
        const val TAG = "PrimaryAdminReceiver"
    }
}
