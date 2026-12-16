package app.tekit

import app.tekit.vpn.CompanionOwnerBridge
import java.net.InetSocketAddress

/**
 * The App's [CompanionOwnerBridge] over the live daemon session. It forwards one connection owner
 * query to the daemon; an unavailable daemon or an unknown owner answers null.
 */
internal class DaemonCompanionOwnerBridge(
    private val client: DaemonClient,
) : CompanionOwnerBridge {
    override fun resolve(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
    ): String? = client.resolveCompanionOwner(protocol, source, target)
}
