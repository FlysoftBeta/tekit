package app.tekit.vpn

/**
 * Which VPN role the current App process runs. The App sets [forwarder] from its resolved role
 * before it starts [TekitVpnService]; false selects the core role.
 */
object VpnProcessMode {
    /** True when this process is the companion forwarder that only offers the main user TUN. */
    @Volatile
    var forwarder: Boolean = false
}
