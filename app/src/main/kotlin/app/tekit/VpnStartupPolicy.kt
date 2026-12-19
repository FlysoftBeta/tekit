package app.tekit

import app.tekit.vpn.VpnState

internal enum class ForwarderAction {
    START,
    STOP,
    NONE,
}

/** Converges the local Companion service against local Android policy and the profile session. */
internal object VpnStartupPolicy {
    fun isLive(state: VpnState): Boolean = state is VpnState.Running || state is VpnState.Starting

    fun followForwarder(
        wanted: Boolean?,
        androidAllowsVpn: Boolean,
        sessionConnected: Boolean,
        state: VpnState,
    ): ForwarderAction {
        val shouldStop = !sessionConnected || wanted == false || (wanted == true && !androidAllowsVpn)
        val live = isLive(state)
        return when {
            shouldStop && live -> ForwarderAction.STOP
            wanted == true && !shouldStop && !live -> ForwarderAction.START
            else -> ForwarderAction.NONE
        }
    }
}
