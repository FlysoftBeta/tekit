package app.tekit.sharing

import android.content.Context
import app.tekit.vpn.PrimaryConnection
import app.tekit.vpn.ProfileBridge

internal class PrimaryProfileBridge(context: Context) : ProfileBridge {
    private val sharing = PrimaryStatusSharing(context)

    override fun connectionId(): String? = withLocalStatusIdentity(sharing::connectionId)

    override fun primary(): PrimaryConnection? = null
}

internal class CompanionProfileBridge(context: Context) : ProfileBridge {
    private val sharing = CompanionStatusSharing(context)

    override fun connectionId(): String? = withLocalStatusIdentity(sharing::connectionId)

    override fun primary(): PrimaryConnection? = withLocalStatusIdentity(sharing::primaryConnection)
}
