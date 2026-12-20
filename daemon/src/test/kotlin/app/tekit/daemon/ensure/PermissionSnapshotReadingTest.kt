package app.tekit.daemon.ensure

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionSnapshotReadingTest {
    private val component = Endpoints.ACCESSIBILITY_COMPONENT

    @Test
    fun anAbsentCompanionReportsAccessibilityDisabledWithoutReadingSettings() {
        val snapshot = readPermissionSnapshot(companionPresent = false) { key ->
            error("unexpected secure setting read: $key")
        }

        assertFalse(snapshot.accessibility)
    }

    @Test
    fun accessibilityNeedsBothTheComponentAndTheFlag() {
        assertFalse(accessibility(services = component, enabled = "0"))
        assertFalse(accessibility(services = null, enabled = "1"))
    }

    @Test
    fun accessibilityAcceptsTheComponentAlongsideOtherComponents() {
        assertTrue(
            accessibility(
                services = "com.example.other/com.example.Service : $component",
                enabled = "1",
            ),
        )
    }

    private fun accessibility(services: String?, enabled: String?): Boolean =
        readPermissionSnapshot(companionPresent = true) { key ->
            when (key) {
                "enabled_accessibility_services" -> services
                "accessibility_enabled" -> enabled
                else -> error("unexpected secure setting read: $key")
            }
        }.accessibility
}
