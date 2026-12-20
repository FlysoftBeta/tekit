package app.tekit.vpn

/** Observes the production acknowledgment that the core attached the forwarder TUN. */
fun isForwarderTunAttachedForSmoke(): Boolean =
    VpnProcessMode.forwarder?.forwarderAttached() == true
