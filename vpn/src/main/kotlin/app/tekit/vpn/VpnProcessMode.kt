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
        fun installCore(backhaul: CoreBackhaul, canRun: () -> Boolean) =
            installation.installCore(backhaul, canRun)

        /** Installs the forwarder VPN capability once after the App verifies the Companion role. */
        fun installForwarder(backhaul: ForwarderBackhaul, canRun: () -> Boolean) =
            installation.installForwarder(backhaul, canRun)

        /** Checks the local policy and any live connection required by the installed role. */
        internal fun serviceAllowed(): Boolean = installation.serviceAllowed()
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

        fun installCore(backhaul: CoreBackhaul, canRun: () -> Boolean) =
            install(Installed.Core(backhaul, canRun))

        fun installForwarder(backhaul: ForwarderBackhaul, canRun: () -> Boolean) =
            install(Installed.Forwarder(backhaul) { canRun() && backhaul.isReady() })

        fun serviceAllowed(): Boolean {
            val capability = installed ?: return false
            return try {
                capability.canRun()
            } catch (_: Exception) {
                false
            }
        }

        @Synchronized
        private fun install(backhaul: Installed) {
            check(installed == null) { "VPN process mode is already installed" }
            installed = backhaul
        }

        private sealed interface Installed {
            val canRun: () -> Boolean

            class Core(val backhaul: CoreBackhaul, override val canRun: () -> Boolean) : Installed
            class Forwarder(val backhaul: ForwarderBackhaul, override val canRun: () -> Boolean) : Installed
        }
    }
}
