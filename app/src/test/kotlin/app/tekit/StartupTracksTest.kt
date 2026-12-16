package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupTracksTest {
    @Test
    fun `primary arms only the core VPN watch`() {
        assertEquals(setOf(StartupTrack.CORE_VPN), StartupTracks.of(RuntimeRole.PRIMARY))
    }

    @Test
    fun `companion arms activation and the forwarder follow watch`() {
        assertEquals(
            setOf(StartupTrack.ACTIVATION, StartupTrack.FORWARDER_VPN),
            StartupTracks.of(RuntimeRole.COMPANION),
        )
    }

    @Test
    fun `unsupported arms no track`() {
        assertTrue(StartupTracks.of(RuntimeRole.UNSUPPORTED).isEmpty())
    }
}
