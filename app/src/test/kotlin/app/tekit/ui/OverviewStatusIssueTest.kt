package app.tekit.ui

import app.tekit.primary.PrimarySnapshot
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.PermissionSnapshot
import app.tekit.state.AppState
import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OverviewStatusIssueTest {
    private val offline = PrimarySnapshot(
        state = AppState(vpnWanted = true),
        daemonGeneration = null,
        daemonStatus = null,
        permissions = null,
        statusText = "Daemon is disconnected",
        lastError = null,
    )
    private val ready = offline.copy(
        daemonGeneration = 1,
        daemonStatus = DaemonStatus(
            pid = 123,
            uid = 1000,
            state = DaemonState.SERVING,
            daemonVersion = "test",
            appUid = 1_010_000,
            appConnected = true,
            cgroupDetached = true,
            lastError = null,
        ),
        permissions = PermissionSnapshot(accessibility = false),
        statusText = "Daemon is ready",
    )
    private val runningVpn = VpnState.Running("core", "", 0)

    @Test
    fun `wanted stopped or failed VPN takes precedence over offline daemon`() {
        assertEquals(StatusIssue.Vpn, statusIssue(offline, VpnState.Stopped))
        assertEquals(StatusIssue.Vpn, statusIssue(offline, VpnState.Failed("VPN startup failed")))
    }

    @Test
    fun `offline daemon is the primary issue while VPN starts runs or is switched off`() {
        val disabled = offline.copy(state = offline.state.copy(vpnWanted = false))

        assertEquals(StatusIssue.Daemon, statusIssue(offline, VpnState.Starting))
        assertEquals(StatusIssue.Daemon, statusIssue(offline, runningVpn))
        assertEquals(StatusIssue.Daemon, statusIssue(disabled, VpnState.Stopped))
    }

    @Test
    fun `disabled accessibility is not an issue without a confirmed Companion`() {
        assertNull(statusIssue(ready, runningVpn))
    }

    @Test
    fun `disabled accessibility is actionable for a confirmed Companion after VPN is ready`() {
        val installed = ready.copy(state = ready.state.copy(companionInstalled = true))

        assertEquals(StatusIssue.Vpn, statusIssue(installed, VpnState.Stopped))
        assertEquals(StatusIssue.Accessibility, statusIssue(installed, runningVpn))
        assertNull(statusIssue(installed.copy(permissions = PermissionSnapshot(accessibility = true)), runningVpn))
    }
}
