package app.tekit

import app.tekit.vpn.VpnState

/** The action of one Companion forwarder follow tick. */
internal enum class ForwarderAction {
    START,
    STOP,
    NONE,
}

/** Pure decisions shared by the startup watches. */
internal object VpnStartupPolicy {
    /** Whether [state] has a service that is starting or running. */
    fun isLive(state: VpnState): Boolean = state is VpnState.Running || state is VpnState.Starting

    /**
     * Convergence of the Companion forwarder for one always-on snapshot.
     *
     * The Companion follows the primary user's `Settings.Secure.always_on_vpn_app`: when it selects
     * [appPackage] and the App holds VPN consent, the service is started unless one is already
     * Running/Starting; when it selects another package or none, a live service is stopped. A
     * missing consent leaves a stopped service stopped.
     */
    fun followForwarder(
        appPackage: String,
        alwaysOnPackage: String?,
        consentPending: Boolean,
        state: VpnState,
    ): ForwarderAction {
        val selected = alwaysOnPackage == appPackage
        return when {
            selected && !consentPending && !isLive(state) -> ForwarderAction.START
            !selected && isLive(state) -> ForwarderAction.STOP
            else -> ForwarderAction.NONE
        }
    }
}
