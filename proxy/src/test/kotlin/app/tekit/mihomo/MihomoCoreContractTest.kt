package app.tekit.mihomo

import java.net.InetSocketAddress
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MihomoCoreContractTest {
    private val source = InetSocketAddress("172.19.0.1", 40000)
    private val target = InetSocketAddress("1.1.1.1", 443)

    @Test
    fun connectionOwnerResolverDelegatesToThreeArgumentLookup() {
        var lookups = 0
        val resolver = ConnectionOwnerResolver { _, _, _ ->
            lookups += 1
            "app.example"
        }

        assertEquals("app.example", resolver.resolve(6, source, target, "companion-tun"))
        assertEquals(1, lookups)
    }

    @Test
    fun forwardTunFdDefaultsToAbsent() {
        val overrides = CoreOverrides(
            tunFd = 10,
            rewriterPort = 8080,
            rewriterRules = emptyList(),
            controller = "127.0.0.1:9090",
            secret = "secret",
            uiDir = "/ui",
            findProcess = true,
        )

        assertNull(overrides.forwardTunFd)
    }

    @Test
    fun forwardTunFdIsEncodedForNativeStart() {
        val json = Json.encodeToString(CoreOverrides.serializer(), overrides(forwardTunFd = 11))

        assertTrue(json.contains("\"forwardTunFd\":11"))
    }

    @Test
    fun nullForwardTunFdLeavesOverridesWithoutAForwardDescriptor() {
        val json = Json.encodeToString(CoreOverrides.serializer(), overrides(forwardTunFd = null))

        assertFalse(json.contains("forwardTunFd"))
    }

    private fun overrides(forwardTunFd: Int?) = CoreOverrides(
        tunFd = 10,
        rewriterPort = 8080,
        rewriterRules = emptyList(),
        controller = "127.0.0.1:9090",
        secret = "secret",
        uiDir = "/ui",
        findProcess = true,
        forwardTunFd = forwardTunFd,
    )
}
