package app.tekit.daemon.ensure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnsurePlanTest {
    @Test
    fun theEngineWithTheAssistantRunsIt() {
        assertEquals(
            listOf(
                EnsureKind.ACCESSIBILITY,
                EnsureKind.VPN_APP_OP,
                EnsureKind.ALWAYS_ON_VPN,
                EnsureKind.VPN_ICON,
                EnsureKind.ASSISTANT,
                EnsureKind.USB_DEBUGGING,
                EnsureKind.BLUETOOTH,
                EnsureKind.DOCUMENTS_UI,
                EnsureKind.VPN_CONSENT,
                EnsureKind.PERSISTENT_APPS,
                EnsureKind.AUTO_ACTIVATION,
            ),
            ensureKinds(includeAssistant = true),
        )
    }

    @Test
    fun theMainEngineIncludesTheAssistant() {
        assertTrue(EnsureKind.ASSISTANT in mainEnsureKinds())
        assertEquals(ensureKinds(includeAssistant = true), mainEnsureKinds())
    }

    @Test
    fun anEngineWithoutTheAssistantOmitsIt() {
        assertFalse(EnsureKind.ASSISTANT in ensureKinds(includeAssistant = false))
    }

    @Test
    fun theAutoActivationMirrorRunsInBothEngines() {
        assertTrue(EnsureKind.AUTO_ACTIVATION in ensureKinds(includeAssistant = true))
        assertTrue(EnsureKind.AUTO_ACTIVATION in ensureKinds(includeAssistant = false))
    }

    @Test
    fun theAssistantIsTheOnlyDifference() {
        val withoutAssistant = ensureKinds(includeAssistant = false)
        val withAssistant = ensureKinds(includeAssistant = true)

        assertTrue(withoutAssistant.isNotEmpty())
        assertEquals(withoutAssistant, withAssistant - EnsureKind.ASSISTANT)
        assertEquals(withAssistant.size, withoutAssistant.size + 1)
    }
}
