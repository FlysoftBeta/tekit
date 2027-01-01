package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResizableActivitiesSettingsTest {
    @Test
    fun enablingForcedResizeIsEnoughAfterRestart() {
        val settings = mutableMapOf("boot_count" to "8")
        ResizableActivitiesSettings.enable(settings::get, settings::put)
        assertEquals("1", settings["force_resizable_activities"])
        assertEquals(setOf("boot_count", "force_resizable_activities", "tekit_resizable_activities_configured_at_boot"),
            settings.keys)
        assertEquals(FloatingAvailability.RESTART_REQUIRED, ResizableActivitiesSettings.availability(settings::get))

        settings["boot_count"] = "9"
        ResizableActivitiesSettings.enable(settings::get, settings::put)
        assertEquals(FloatingAvailability.READY, ResizableActivitiesSettings.availability(settings::get))
    }

    @Test
    fun teardownDisablesForcedResizeAndClearsThePendingBoot() {
        val settings = mutableMapOf<String, String?>("boot_count" to "8")
        ResizableActivitiesSettings.enable(settings::get, settings::put)
        ResizableActivitiesSettings.reset(settings::get, settings::put)
        assertEquals("0", settings["force_resizable_activities"])
        assertNull(settings["tekit_resizable_activities_configured_at_boot"])
        assertEquals(FloatingAvailability.DISABLED, ResizableActivitiesSettings.availability(settings::get))
    }
}
