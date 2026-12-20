package app.tekit.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedPrimaryPreferencesTest {
    @Test
    fun `only settled preferences reach Companion after a restart during first setup`() {
        val seeded = AppState(installerConfigPending = true)
        val restarted = AppStateCodec.decode(AppStateCodec.encode(seeded))
        assertNull(restarted.toSharedPrimaryPreferences())
        assertNull(restarted.copy(vpnWanted = false).toSharedPrimaryPreferences())

        val settled = restarted.copy(config = AppConfig(autoActivation = false), installerConfigPending = false)
        assertEquals(SharedPrimaryPreferences(false, true), settled.toSharedPrimaryPreferences())
    }

    @Test
    fun `shared preferences reflect the two switches in the product state`() {
        val initial = AppState(config = AppConfig(autoActivation = false), vpnWanted = true)
        assertEquals(SharedPrimaryPreferences(false, true), initial.toSharedPrimaryPreferences())

        val withDebugging = initial.copy(config = initial.config.copy(usbDebugging = true))
        assertEquals(SharedPrimaryPreferences(false, true), withDebugging.toSharedPrimaryPreferences())

        val withActivation = withDebugging.copy(config = withDebugging.config.copy(autoActivation = true))
        assertEquals(SharedPrimaryPreferences(true, true), withActivation.toSharedPrimaryPreferences())

        val withVpnOff = withActivation.copy(vpnWanted = false)
        assertEquals(SharedPrimaryPreferences(true, false), withVpnOff.toSharedPrimaryPreferences())
    }
}
