package app.tekit.vpn

/** The VPN capability installed by the App's process entry point. */
enum class VpnProcessMode {
    DISABLED,
    CORE,
    FORWARDER;

    companion object {
        val current: VpnProcessMode get() = CrossProfileVpnSession.processMode

        internal val forwarder: Boolean get() = current == FORWARDER
    }
}
