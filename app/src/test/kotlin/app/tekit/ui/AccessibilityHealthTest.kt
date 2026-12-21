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
            health(connected = false, enabledServices = "other.app/.Reader:$shortComponent.Extra"),
        )
        assertEquals(
            AccessibilityHealth.DISABLED,
            health(connected = false, enabledServices = "", accessibilityEnabled = null),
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
    fun `a listed component is disabled when the global switch is off or unset`() {
        for (setting in listOf("0", "")) {
            assertEquals(
                AccessibilityHealth.DISABLED,
                health(connected = false, enabledServices = shortComponent, accessibilityEnabled = setting),
            )
        }
    }

    @Test
    fun `a local binding wins over disabled or unreadable configuration`() {
        assertEquals(
            AccessibilityHealth.CONNECTED,
            health(connected = true, enabledServices = fullComponent, accessibilityEnabled = "0"),
        )
        assertEquals(
            AccessibilityHealth.CONNECTED,
            health(connected = true, enabledServices = null, accessibilityEnabled = null),
        )
    }

    @Test
    fun `unreadable configuration without a binding reports unavailable`() {
        assertEquals(AccessibilityHealth.UNAVAILABLE, health(connected = false, enabledServices = null))
        assertEquals(
            AccessibilityHealth.UNAVAILABLE,
            health(connected = false, enabledServices = shortComponent, accessibilityEnabled = null),
        )
    }

    private fun health(connected: Boolean, enabledServices: String?, accessibilityEnabled: String? = "1") =
        accessibilityHealth(connected, enabledServices, accessibilityEnabled, fullComponent, shortComponent)
}
