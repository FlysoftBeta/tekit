package app.tekit.vpn

import java.net.InetSocketAddress

/** mihomo inbound name of the second TUN, which carries the Companion main user's traffic. */
const val COMPANION_TUN_INBOUND = "companion-tun"

/**
 * Resolves the owner of a connection that arrived on the Companion TUN.
 *
 * The Companion App installs an implementation as its bridge provider. The provider resolves the
 * owner in the main user with [ConnectionOwners], the daemon carries the request and answer, and the
 * Managed core receives the name. The daemon and App sides of that request live outside this module.
 */
interface CompanionOwnerBridge {
    fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String?
}

/** The bridge installed in the current process; null until the Companion App has installed one. */
object CompanionOwnerBridgeRegistry {
    @Volatile
    var bridge: CompanionOwnerBridge? = null
}
