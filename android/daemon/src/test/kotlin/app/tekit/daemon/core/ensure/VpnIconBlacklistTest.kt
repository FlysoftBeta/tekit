package app.tekit.daemon.core.ensure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VpnIconBlacklistTest {
    @Test
    fun unsetSettingKeepsTheSystemUiDefaults() {
        assertEquals("rotate,headset,vpn", VpnIconEnsurer.hideVpnIcon(null))
    }

    @Test
    fun existingEntriesArePreserved() {
        assertEquals("rotate,volume,vpn", VpnIconEnsurer.hideVpnIcon("rotate, volume,"))
    }

    @Test
    fun emptySettingOnlyHidesTheVpnIcon() {
        assertEquals("vpn", VpnIconEnsurer.hideVpnIcon(""))
    }

    @Test
    fun alreadyHiddenNeedsNoWrite() {
        assertNull(VpnIconEnsurer.hideVpnIcon("rotate,vpn,headset"))
    }
}
