package app.tekit.primary

import android.content.Context
import android.content.Intent
import app.tekit.ManagementAuthority
import app.tekit.sharing.ProfileStatusSharingActivity
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.CrossProfileVpnState
import app.tekit.vpn.companionVpnAuthorizationIntent

/** Decides which authorization Primary may request for the user's Connect Companion action. */
internal object PrimaryCompanionConnection {
    fun start(context: Context): Intent? =
        if (canConnect(context)) ProfileStatusSharingActivity.connectCompanionIntent(context) else null

    fun afterStatusSharing(context: Context, shared: Boolean): Intent? =
        if (shared && canConnect(context)) companionVpnAuthorizationIntent(context) else null

    private fun canConnect(context: Context): Boolean = canConnect(
        primaryAllowed = ManagementAuthority(context)::primaryAllowed,
        vpnSession = { CrossProfileVpnSession.state.value },
    )

    internal fun canConnect(
        primaryAllowed: () -> Boolean,
        vpnSession: () -> CrossProfileVpnState,
    ): Boolean = primaryAllowed() && vpnSession() == CrossProfileVpnState.Disconnected
}
