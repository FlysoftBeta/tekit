package app.tekit.sharing

import app.tekit.state.SharedPrimaryPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class CompanionStatusViewTest {
    @Test
    fun `missing persisted grant prompts for a connection`() {
        val lastPreferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        assertEquals(CompanionStatusView.Unpaired, companionStatusView(false, null))
        assertEquals(CompanionStatusView.Unpaired, companionStatusView(false, lastPreferences))
    }

    @Test
    fun `existing grant permits disconnect while its live preferences are unavailable`() {
        assertEquals(CompanionStatusView.Unavailable, companionStatusView(true, null))
    }

    @Test
    fun `live preferences render even if both switches are off`() {
        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        assertEquals(CompanionStatusView.Ready(preferences), companionStatusView(true, preferences))
    }
}
