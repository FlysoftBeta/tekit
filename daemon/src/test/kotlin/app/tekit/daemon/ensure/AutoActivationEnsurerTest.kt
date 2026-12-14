package app.tekit.daemon.ensure

import app.tekit.protocol.DevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoActivationEnsurerTest {
    private fun policy(enabled: Boolean) = DevicePolicy(
        usbDebugging = false,
        allowDocumentsUi = false,
        allowBluetooth = false,
        vpnEnabled = false,
        autoActivation = enabled,
        alwaysRunApps = emptyList(),
        assistantEnabled = true,
    )

    @Test
    fun anEnabledPolicyWritesOneWhenTheMirrorIsMissing() {
        var stored: String? = null
        val writes = mutableListOf<String?>()
        val ensurer = AutoActivationEnsurer(
            read = { stored },
            write = { value ->
                writes += value
                stored = value
            },
        )

        ensurer.apply(policy(enabled = true))

        assertEquals("1", stored)
        assertEquals(listOf<String?>("1"), writes)
    }

    @Test
    fun aDisabledPolicyWritesZero() {
        var stored: String? = null
        val ensurer = AutoActivationEnsurer(
            read = { stored },
            write = { value -> stored = value },
        )

        ensurer.apply(policy(enabled = false))

        assertEquals("0", stored)
    }

    @Test
    fun anAlreadyMatchingMirrorIsNotRewritten() {
        for (value in listOf("1", "0")) {
            val enabled = value == "1"
            val writes = mutableListOf<String?>()
            val ensurer = AutoActivationEnsurer(
                read = { value },
                write = { written -> writes += written },
            )

            ensurer.apply(policy(enabled = enabled))

            assertTrue("value $value was rewritten", writes.isEmpty())
        }
    }

    @Test
    fun aStaleMirrorIsRepaired() {
        var stored: String? = "1"
        val writes = mutableListOf<String?>()
        val ensurer = AutoActivationEnsurer(
            read = { stored },
            write = { value ->
                writes += value
                stored = value
            },
        )

        ensurer.apply(policy(enabled = false))

        assertEquals("0", stored)
        assertEquals(listOf<String?>("0"), writes)
    }

    @Test
    fun theMirrorValueIsOneOrZero() {
        assertEquals("1", autoActivationMirrorValue(true))
        assertEquals("0", autoActivationMirrorValue(false))
    }

    @Test
    fun clearingAnExistingMirrorWritesNull() {
        var stored: String? = "1"
        val writes = mutableListOf<String?>()

        val cleared = clearAutoActivationMirror(
            read = { stored },
            write = { value ->
                writes += value
                stored = value
            },
        )

        assertTrue(cleared)
        assertEquals(listOf<String?>(null), writes)
    }

    @Test
    fun clearingAMissingMirrorWritesNothing() {
        val writes = mutableListOf<String?>()

        val cleared = clearAutoActivationMirror(
            read = { null },
            write = { value -> writes += value },
        )

        assertFalse(cleared)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun aReadFailurePropagatesToTheCaller() {
        val failure = IllegalStateException("the settings provider is unavailable")

        val thrown = runCatching {
            clearAutoActivationMirror(
                read = { throw failure },
                write = {},
            )
        }.exceptionOrNull()

        assertEquals(failure, thrown)
    }

    @Test
    fun aWriteFailurePropagatesToTheCaller() {
        val failure = IllegalStateException("the settings provider refused")

        val thrown = runCatching {
            clearAutoActivationMirror(
                read = { "1" },
                write = { throw failure },
            )
        }.exceptionOrNull()

        assertEquals(failure, thrown)
    }
}
