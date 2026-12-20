package app.tekit.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessibilityHealthTest {
    private val fullComponent = "app.tekit/app.tekit.EngineerModeActivationService"
    private val shortComponent = "app.tekit/.EngineerModeActivationService"

    @Test
    fun `no enabled entry for Tekit reports disabled`() {
        assertEquals(AccessibilityHealth.DISABLED, health(connected = false, enabledServices = ""))
        assertEquals(
            AccessibilityHealth.DISABLED,
            health(connected = false, accessibilityEnabled = null, enabledServices = ""),
        )
        assertEquals(
            AccessibilityHealth.DISABLED,
            health(connected = false, enabledServices = "other.app/.Reader:$shortComponent.Extra"),
        )
    }

    @Test
    fun `full or abbreviated Tekit entry without a binding reports configured`() {
        for (entry in listOf(fullComponent, shortComponent)) {
            assertEquals(
                AccessibilityHealth.CONFIGURED_UNBOUND,
                health(connected = false, enabledServices = "other.app/.Reader:$entry"),
            )
        }
    }

    @Test
    fun `overall accessibility off reports disabled even when Tekit is listed`() {
        assertEquals(
            AccessibilityHealth.DISABLED,
            health(connected = false, accessibilityEnabled = false, enabledServices = shortComponent),
        )
        assertEquals(
            AccessibilityHealth.DISABLED,
            health(connected = false, accessibilityEnabled = false, enabledServices = null),
        )
    }

    @Test
    fun `a local binding establishes connection even when configuration cannot be read`() {
        assertEquals(AccessibilityHealth.CONNECTED, health(connected = true, enabledServices = fullComponent))
        assertEquals(
            AccessibilityHealth.CONNECTED,
            health(connected = true, accessibilityEnabled = null, enabledServices = null),
        )
        assertEquals(
            AccessibilityHealth.CONNECTED,
            health(connected = true, accessibilityEnabled = false, enabledServices = null),
        )
    }

    @Test
    fun `unreadable configuration without a binding reports unavailable`() {
        assertEquals(AccessibilityHealth.UNAVAILABLE, health(connected = false, enabledServices = null))
        assertEquals(
            AccessibilityHealth.UNAVAILABLE,
            health(connected = false, accessibilityEnabled = null, enabledServices = fullComponent),
        )
    }

    private fun health(connected: Boolean, enabledServices: String?, accessibilityEnabled: Boolean? = true) =
        accessibilityHealth(connected, accessibilityEnabled, enabledServices, fullComponent, shortComponent)
}
