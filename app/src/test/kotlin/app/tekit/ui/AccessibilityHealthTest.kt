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
    fun `losing the binding preserves the configured status until the component is removed`() {
        assertEquals(AccessibilityHealth.CONNECTED, health(true, shortComponent))
        assertEquals(AccessibilityHealth.CONFIGURED_UNBOUND, health(false, shortComponent))
        assertEquals(AccessibilityHealth.DISABLED, health(false, "other.app/.Reader"))
    }

    @Test
    fun `a local binding establishes connection even when configuration cannot be read`() {
        assertEquals(AccessibilityHealth.CONNECTED, health(connected = true, enabledServices = fullComponent))
        assertEquals(AccessibilityHealth.CONNECTED, health(connected = true, enabledServices = null))
    }

    @Test
    fun `unreadable configuration without a binding reports unavailable`() {
        assertEquals(AccessibilityHealth.UNAVAILABLE, health(connected = false, enabledServices = null))
    }

    private fun health(connected: Boolean, enabledServices: String?) =
        accessibilityHealth(connected, enabledServices, fullComponent, shortComponent)
}
