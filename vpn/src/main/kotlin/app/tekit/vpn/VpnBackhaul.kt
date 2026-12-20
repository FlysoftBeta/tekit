package app.tekit.vpn

/** The App's backhaul for the local VPN service. */
interface VpnBackhaul : CompanionTunChannel, CompanionOwnerBridge {
    /** Reports core readiness and the token of the mounted Companion TUN, when present. */
    fun reportCoreTun(ready: Boolean, token: String?)

    /** Whether the forwarder has a backhaul ready to take its TUN. */
    fun isReady(): Boolean

    /** Whether the core mounted the forwarder's current TUN. */
    fun forwarderAttached(): Boolean

    /** Handles expiry of the forwarder's attachment deadline. */
    fun forwarderAttachFailed()
}
