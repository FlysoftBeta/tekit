package app.tekit.vpn

internal enum class ForwarderAction {
    START,
    STOP,
    NONE,
}

/** Converges the local VPN service against Primary's live preference and local Android policy. */
internal object VpnStartupPolicy {
    fun isLive(state: VpnState): Boolean = state is VpnState.Running || state is VpnState.Starting

    fun followForwarder(
        wanted: Boolean?,
        androidAllowsVpn: Boolean,
        state: VpnState,
    ): ForwarderAction {
        val shouldRun = wanted == true && androidAllowsVpn
        val live = isLive(state)
        return when {
            !shouldRun && live -> ForwarderAction.STOP
            shouldRun && !live -> ForwarderAction.START
            else -> ForwarderAction.NONE
        }
    }
}
