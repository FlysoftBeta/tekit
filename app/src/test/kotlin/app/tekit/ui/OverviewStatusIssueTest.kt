package app.tekit.ui

import app.tekit.primary.ProductRuntime
import app.tekit.state.AppState
import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Test

class OverviewStatusIssueTest {
    private val offline = ProductRuntime.Snapshot(
        state = AppState(vpnWanted = true),
        daemonGeneration = null,
        daemonAttached = false,
        daemonStatus = null,
        permissions = null,
        statusText = "Daemon is disconnected",
        lastError = null,
    )

    @Test
    fun `offline daemon leaves wanted VPN start and retry actionable`() {
        assertEquals(StatusIssue.Vpn, statusIssue(offline, VpnState.Stopped))
        assertEquals(StatusIssue.Vpn, statusIssue(offline, VpnState.Failed("VPN startup failed")))
    }

    @Test
    fun `offline daemon is the primary issue while VPN starts runs or is switched off`() {
        val disabled = offline.copy(state = offline.state.copy(vpnWanted = false))

        assertEquals(StatusIssue.Daemon, statusIssue(offline, VpnState.Starting))
        assertEquals(StatusIssue.Daemon, statusIssue(offline, VpnState.Running("core", "", 0)))
        assertEquals(StatusIssue.Daemon, statusIssue(disabled, VpnState.Stopped))
    }
}
