package app.tekit.vpn

/** What the App observes about the VPN service. */
sealed interface VpnState {
    data object Stopped : VpnState
    data object Starting : VpnState
    data class Running(val controller: String, val secret: String, val rewriterPort: Int) : VpnState
    data class Failed(val message: String) : VpnState
}

/** The outcome of applying a new mihomo profile without recreating the VPN. */
sealed interface KernelReloadState {
    data object Idle : KernelReloadState
    data object Running : KernelReloadState
    data object Succeeded : KernelReloadState
    data class Failed(val message: String) : KernelReloadState
}

/** An interactive login requested by one running Tailscale outbound. */
class TailscaleLogin internal constructor(val id: Long, val name: String, val url: String)
