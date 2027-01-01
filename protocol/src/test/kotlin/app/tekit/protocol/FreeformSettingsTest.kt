package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FreeformSettingsTest {
    @Test
    fun repairedFlagsBecomeReadyOnTheNextBoot() {
        val settings = mutableMapOf("boot_count" to "8", "enable_freeform_support" to "1")
        FreeformSettings.enable(settings::get, settings::put)
        assertEquals("1", settings["force_resizable_activities"])
        assertEquals(FreeformAvailability.RESTART_REQUIRED, FreeformSettings.availability(settings::get))

        settings["boot_count"] = "9"
        FreeformSettings.enable(settings::get, settings::put)
        assertEquals(FreeformAvailability.READY, FreeformSettings.availability(settings::get))
    }

    @Test
    fun teardownDisablesBothFlagsAndClearsThePendingBoot() {
        val settings = mutableMapOf<String, String?>("boot_count" to "8")
        FreeformSettings.enable(settings::get, settings::put)
        FreeformSettings.reset(settings::get, settings::put)
        assertEquals("0", settings["enable_freeform_support"])
        assertEquals("0", settings["force_resizable_activities"])
        assertNull(settings["tekit_freeform_configured_at_boot"])
        assertEquals(FreeformAvailability.DISABLED, FreeformSettings.availability(settings::get))
    }
}
