package app.tekit.vpn

/** The VPN capability installed by the App's process entry point. */
enum class VpnProcessMode {
    DISABLED,
    CORE,
    FORWARDER;

    companion object {
        private val installation = Installation()

        val current: VpnProcessMode get() = installation.mode
        internal val core: CoreBackhaul? get() = installation.core
        internal val forwarder: ForwarderBackhaul? get() = installation.forwarder

        /** Installs the Core VPN capability once after the App verifies the Primary role. */
        fun installCore(backhaul: CoreBackhaul) = installation.installCore(backhaul)

        /** Installs the forwarder VPN capability once after the App verifies the Companion role. */
        fun installForwarder(backhaul: ForwarderBackhaul) = installation.installForwarder(backhaul)
    }

    internal class Installation {
        @Volatile
        private var installed: Installed? = null

        val mode: VpnProcessMode
            get() = when (installed) {
                null -> DISABLED
                is Installed.Core -> CORE
                is Installed.Forwarder -> FORWARDER
            }
        val core: CoreBackhaul? get() = (installed as? Installed.Core)?.backhaul
        val forwarder: ForwarderBackhaul? get() = (installed as? Installed.Forwarder)?.backhaul

        fun installCore(backhaul: CoreBackhaul) = install(Installed.Core(backhaul))
        fun installForwarder(backhaul: ForwarderBackhaul) = install(Installed.Forwarder(backhaul))

        @Synchronized
        private fun install(backhaul: Installed) {
            check(installed == null) { "VPN process mode is already installed" }
            installed = backhaul
        }

        private sealed interface Installed {
            class Core(val backhaul: CoreBackhaul) : Installed
            class Forwarder(val backhaul: ForwarderBackhaul) : Installed
        }
    }
}
