package app.tekit.vpn

/** The VPN capability installed by the App's process entry point. */
enum class VpnProcessMode {
    DISABLED,
    CORE,
    FORWARDER;

    companion object {
        @Volatile
        private var installation: Installation? = null

        val current: VpnProcessMode get() = installation?.mode ?: DISABLED
        internal val backhaul: VpnBackhaul get() = checkNotNull(installation).backhaul

        /** Installs the VPN capability once after the App verifies the local process role. */
        @Synchronized
        fun install(mode: VpnProcessMode, backhaul: VpnBackhaul) {
            require(mode != DISABLED)
            check(installation == null)
            installation = Installation(mode, backhaul)
        }

        private class Installation(val mode: VpnProcessMode, val backhaul: VpnBackhaul)
    }
}
