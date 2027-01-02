package app.tekit.daemon.system

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilitySettingsTest {
    @Test
    fun reconcileKeepsOtherServicesAndReplacesRetiredTekitServices() {
        val settings = Fixture("$OTHER:${Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS.joinToString(":")}", "0")

        settings.accessibility.reconcile()

        assertEquals("$OTHER:${Endpoints.ACCESSIBILITY_COMPONENT}", settings.accessibility.services())
        assertEquals("1", settings.accessibility.enabledFlag())
        settings.writes.clear()
        settings.accessibility.reconcile()
        assertTrue(settings.writes.isEmpty())
    }

    @Test
    fun reconcileRepairsTheFlagWhenTekitIsAlreadyListed() {
        val settings = Fixture(Endpoints.ACCESSIBILITY_COMPONENT, "0")

        settings.accessibility.reconcile()

        assertEquals(listOf(ENABLED to "1"), settings.writes)
    }

    @Test
    fun releaseKeepsOtherServicesEnabled() {
        val settings = Fixture("${Endpoints.ACCESSIBILITY_COMPONENT}:$OTHER", "1")

        settings.accessibility.release()

        assertEquals(listOf(SERVICES to OTHER), settings.writes)
    }

    @Test
    fun releaseDisablesAccessibilityWhenNoServicesRemain() {
        val settings = Fixture(Endpoints.ACCESSIBILITY_COMPONENT, "1")

        settings.accessibility.release()

        assertEquals(listOf(SERVICES to "", ENABLED to "0"), settings.writes)
        settings.writes.clear()
        settings.accessibility.release()
        assertTrue(settings.writes.isEmpty())
    }

    private class Fixture(services: String, enabled: String) {
        private val values = mutableMapOf<String, String?>(SERVICES to services, ENABLED to enabled)
        val writes = mutableListOf<Pair<String, String?>>()
        val accessibility = AccessibilitySettings(values::get) { key, value ->
            writes += key to value
            values[key] = value
        }
    }

    private companion object {
        const val SERVICES = "enabled_accessibility_services"
        const val ENABLED = "accessibility_enabled"
        const val OTHER = "com.example.reader/.Reader"
    }
}
