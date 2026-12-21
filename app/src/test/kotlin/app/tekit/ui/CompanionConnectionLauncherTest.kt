package app.tekit.ui

import app.tekit.ManagementAuthority
import app.tekit.sharing.PrimarySharingView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionConnectionLauncherTest {
    @Test
    fun `connecting Companion requires the selected profile and management authority`() {
        var selectedProfile: Int? = 10
        var hasPolicyAuthority = true
        fun canConnect() = canConnectCompanion(
            primaryAllowed = { ManagementAuthority.primaryAllowed(10, { selectedProfile }, { hasPolicyAuthority }) },
            sharing = PrimarySharingView.Inactive,
        )

        assertTrue(canConnect())
        selectedProfile = 11
        assertFalse(canConnect())
        selectedProfile = 10
        hasPolicyAuthority = false
        assertFalse(canConnect())
    }

    @Test
    fun `only an inactive connection allows a new Companion handoff`() {
        fun canConnect(sharing: PrimarySharingView) = canConnectCompanion(
            primaryAllowed = { true },
            sharing = sharing,
        )

        assertTrue(canConnect(PrimarySharingView.Inactive))
        assertFalse(canConnect(PrimarySharingView.Pending))
        assertFalse(canConnect(PrimarySharingView.Shared))
        assertFalse(canConnect(PrimarySharingView.Unavailable))
    }
}
