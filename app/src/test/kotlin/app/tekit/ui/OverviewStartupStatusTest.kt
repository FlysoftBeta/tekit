package app.tekit.ui

import app.tekit.ProductRuntime
import app.tekit.protocol.SprdStartupStatus
import app.tekit.state.AppState
import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OverviewStartupStatusTest {
    private val connected = ProductRuntime.Snapshot(
        state = AppState(),
        daemonConnected = true,
        daemonStatus = null,
        permissions = null,
        statusText = "",
        lastError = null,
    )

    @Test
    fun unreadableStartupPolicyLeavesAnOtherwiseHealthyOverviewNormal() {
        assertNull(issue(null))
        assertNull(issue(SprdStartupStatus(null, null, null)))
        assertNull(issue(SprdStartupStatus(true, null, true)))
    }

    @Test
    fun aConfirmedMissingEntryIsShownEvenWhenOtherEntriesCannotBeRead() {
        assertEquals(StatusIssue.SprdStartup, issue(SprdStartupStatus(false, null, null)))
        assertEquals(StatusIssue.SprdStartup, issue(SprdStartupStatus(true, false, true)))
        assertEquals(StatusIssue.SprdStartup, issue(SprdStartupStatus(null, true, false)))
    }

    private fun issue(startup: SprdStartupStatus?) =
        statusIssue(connected, VpnState.Starting, accessibilityConnected = true, sprdStartup = startup)
}
