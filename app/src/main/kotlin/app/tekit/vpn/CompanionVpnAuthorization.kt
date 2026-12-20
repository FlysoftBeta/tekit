package app.tekit.vpn

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PatternMatcher
import app.tekit.R
import app.tekit.primary.PrimaryAdminReceiver

/** The Profile Owner forwards the VPN read grant from the work profile to its parent. */
internal fun companionVpnAuthorizationIntent(context: Context): Intent {
    val packageName = context.packageName
    val admin = ComponentName(context, PrimaryAdminReceiver::class.java)
    val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java)) {
        context.getString(R.string.vpn_pair_unavailable)
    }
    val filter = IntentFilter(CrossProfileVpnSession.AUTHORIZATION_ACTION).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataScheme("content")
        addDataAuthority("$packageName.vpn-session", null)
        addDataPath("/connect/", PatternMatcher.PATTERN_PREFIX)
    }
    manager.addCrossProfileIntentFilter(admin, filter, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
    val authorization = CrossProfileVpnSession.authorizationIntent(context, CrossProfileVpnAuthorizationActivity::class.java)
    return checkNotNull(authorization) {
        context.getString(R.string.vpn_pair_unavailable)
    }
}
