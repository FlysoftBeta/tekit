package app.tekit.daemon.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VpnIconBlacklistTest {
    @Test
    fun unsetSettingKeepsTheSystemUiDefaults() {
        assertEquals("rotate,headset,vpn", PermissionGuard.hideVpnIcon(null))
    }

    @Test
    fun existingEntriesArePreserved() {
        assertEquals("rotate,volume,vpn", PermissionGuard.hideVpnIcon("rotate, volume,"))
    }

    @Test
    fun emptySettingOnlyHidesTheVpnIcon() {
        assertEquals("vpn", PermissionGuard.hideVpnIcon(""))
    }

    @Test
    fun alreadyHiddenNeedsNoWrite() {
        assertNull(PermissionGuard.hideVpnIcon("rotate,vpn,headset"))
    }
}
