package app.tekit.vpn

import android.content.Context
import android.content.Intent
import app.tekit.R
import app.tekit.primary.prepareCompanionGrantIntent

/** The Profile Owner forwards the VPN read grant from the work profile to its parent. */
internal fun companionVpnAuthorizationIntent(context: Context): Intent {
    val authorization = CrossProfileVpnSession.authorizationUri(context)?.let { uri ->
        prepareCompanionGrantIntent(
            context, CrossProfileVpnSession.AUTHORIZATION_ACTION, uri, "/connect/",
            CrossProfileVpnAuthorizationActivity::class.java,
        )
    }
    return checkNotNull(authorization) {
        context.getString(R.string.vpn_pair_unavailable)
    }
}
