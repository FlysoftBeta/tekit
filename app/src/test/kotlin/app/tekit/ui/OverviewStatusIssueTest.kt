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
    private val installed = ready.copy(state = ready.state.copy(companionInstalled = true))
    private val configured = installed.copy(permissions = PermissionSnapshot(accessibility = true))
    private val runningVpn = VpnState.Running("core", "", 0)

    @Test
    fun `wanted stopped or failed VPN takes precedence over offline daemon`() {
        assertEquals(StatusIssue.Vpn, statusIssue(offline, VpnState.Stopped, accessibilityConnected = null))
        assertEquals(
            StatusIssue.Vpn,
            statusIssue(offline, VpnState.Failed("VPN startup failed"), accessibilityConnected = null),
        )
    }

    @Test
    fun `offline daemon is the primary issue while VPN starts runs or is switched off`() {
        val offlineWithCompanion = offline.copy(state = installed.state)
        val disabled = offlineWithCompanion.copy(state = installed.state.copy(vpnWanted = false))

        assertEquals(
            StatusIssue.Daemon,
            statusIssue(offlineWithCompanion, VpnState.Starting, accessibilityConnected = false),
        )
        assertEquals(
            StatusIssue.Daemon,
            statusIssue(offlineWithCompanion, runningVpn, accessibilityConnected = false),
        )
        assertEquals(StatusIssue.Daemon, statusIssue(disabled, VpnState.Stopped, accessibilityConnected = false))
    }

    @Test
    fun `accessibility issues require a confirmed Companion installation`() {
        assertNull(statusIssue(ready, runningVpn, accessibilityConnected = null))
        assertNull(statusIssue(ready, runningVpn, accessibilityConnected = false))
    }

    @Test
    fun `accessibility configuration is actionable when settings report disabled and there is no binding`() {
        assertEquals(
            StatusIssue.AccessibilityConfiguration,
            statusIssue(installed, runningVpn, accessibilityConnected = null),
        )
        assertEquals(
            StatusIssue.AccessibilityConfiguration,
            statusIssue(installed, runningVpn, accessibilityConnected = false),
        )
    }

    @Test
    fun `live accessibility binding takes precedence over disabled settings`() {
        assertNull(statusIssue(installed, runningVpn, accessibilityConnected = true))
    }

    @Test
    fun `enabled settings need a live observation to report a binding issue`() {
        assertEquals(
            StatusIssue.AccessibilityBinding,
            statusIssue(configured, runningVpn, accessibilityConnected = false),
        )
        assertNull(statusIssue(configured, runningVpn, accessibilityConnected = true))
        assertNull(statusIssue(configured, runningVpn, accessibilityConnected = null))
    }

    @Test
    fun `wanted stopped VPN takes precedence over accessibility issues`() {
        assertEquals(StatusIssue.Vpn, statusIssue(installed, VpnState.Stopped, accessibilityConnected = false))
        assertEquals(StatusIssue.Vpn, statusIssue(configured, VpnState.Stopped, accessibilityConnected = false))
    }
}
