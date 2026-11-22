package app.tekit.ui

import androidx.annotation.StringRes
import app.tekit.R
import app.tekit.vpn.VpnState

@StringRes
internal fun VpnState.labelRes(): Int = when (this) {
    VpnState.Stopped -> R.string.vpn_stopped
    VpnState.Starting -> R.string.vpn_starting
    is VpnState.Running -> R.string.vpn_running
    is VpnState.Failed -> R.string.vpn_failed
}
