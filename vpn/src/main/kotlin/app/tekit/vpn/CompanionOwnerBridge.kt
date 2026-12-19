package app.tekit.vpn

import java.net.InetSocketAddress

/** mihomo inbound name of the second TUN, which carries the Companion main user's traffic. */
const val COMPANION_TUN_INBOUND = "companion-tun"

/**
 * Resolves the owner of a connection that arrived on the Companion TUN.
 *
 * The Managed core sends the lookup to the Main User, where [ConnectionOwners] resolves the name.
 */
interface CompanionOwnerBridge {
    fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String?
}

/** The bridge installed in the process that hosts the core. */
object CompanionOwnerBridgeRegistry {
    @Volatile
    var bridge: CompanionOwnerBridge? = null
}
