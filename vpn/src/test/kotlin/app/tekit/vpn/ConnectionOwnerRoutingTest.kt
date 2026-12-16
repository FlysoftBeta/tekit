package app.tekit.vpn

import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionOwnerRoutingTest {
    private val protocol = 6
    private val source = InetSocketAddress("10.0.0.2", 40000)
    private val target = InetSocketAddress("203.0.113.10", 443)
    private var localCalls = 0

    private val local: (Int, InetSocketAddress, InetSocketAddress) -> String? = { _, _, _ ->
        localCalls++
        "managed-app"
    }

    private class Bridge(private val answer: String?) : CompanionOwnerBridge {
        var calls = 0
        var protocol: Int? = null
        var source: InetSocketAddress? = null
        var target: InetSocketAddress? = null

        override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? {
            calls++
            this.protocol = protocol
            this.source = source
            this.target = target
            return answer
        }
    }

    @Test
    fun companionTunAsksTheCompanionBridgeOnly() {
        val bridge = Bridge("companion-app")
        val routing = ConnectionOwnerRouting(local, companionBridge = { bridge })

        assertEquals("companion-app", routing.resolve(protocol, source, target, COMPANION_TUN_INBOUND))
        assertEquals(1, bridge.calls)
        assertEquals(protocol, bridge.protocol)
        assertEquals(source, bridge.source)
        assertEquals(target, bridge.target)
        assertEquals(0, localCalls)
    }

    @Test
    fun defaultTunResolvesTheOwnerInTheCurrentUser() {
        val bridge = Bridge("companion-app")
        val routing = ConnectionOwnerRouting(local, companionBridge = { bridge })

        assertEquals("managed-app", routing.resolve(protocol, source, target, "DEFAULT-TUN"))
        assertEquals(0, bridge.calls)
        assertEquals(1, localCalls)
    }

    @Test
    fun nullInboundResolvesTheOwnerInTheCurrentUser() {
        val bridge = Bridge("companion-app")
        val routing = ConnectionOwnerRouting(local, companionBridge = { bridge })

        assertEquals("managed-app", routing.resolve(protocol, source, target, null))
        assertEquals(0, bridge.calls)
        assertEquals(1, localCalls)
    }

    @Test
    fun companionTunWithoutABridgeIsUnknown() {
        val routing = ConnectionOwnerRouting(local, companionBridge = { null })

        assertNull(routing.resolve(protocol, source, target, COMPANION_TUN_INBOUND))
        assertEquals(0, localCalls)
    }

    @Test
    fun companionTunWithANullBridgeAnswerIsUnknown() {
        val bridge = Bridge(null)
        val routing = ConnectionOwnerRouting(local, companionBridge = { bridge })

        assertNull(routing.resolve(protocol, source, target, COMPANION_TUN_INBOUND))
        assertEquals(1, bridge.calls)
        assertEquals(0, localCalls)
    }

    @Test
    fun threeArgumentResolveStaysInTheCurrentUser() {
        val bridge = Bridge("companion-app")
        val routing = ConnectionOwnerRouting(local, companionBridge = { bridge })

        assertEquals("managed-app", routing.resolve(protocol, source, target))
        assertEquals(0, bridge.calls)
        assertEquals(1, localCalls)
    }

    @Test
    fun theRegistrySuppliesTheCompanionBridge() {
        val previous = CompanionOwnerBridgeRegistry.bridge
        CompanionOwnerBridgeRegistry.bridge = Bridge("companion-app")
        try {
            val routing = ConnectionOwnerRouting(local)
            assertEquals("companion-app", routing.resolve(protocol, source, target, COMPANION_TUN_INBOUND))
        } finally {
            CompanionOwnerBridgeRegistry.bridge = previous
        }
    }

    @Test
    fun anAbsentRegistryBridgeIsUnknown() {
        val previous = CompanionOwnerBridgeRegistry.bridge
        CompanionOwnerBridgeRegistry.bridge = null
        try {
            val routing = ConnectionOwnerRouting(local)
            assertNull(routing.resolve(protocol, source, target, COMPANION_TUN_INBOUND))
        } finally {
            CompanionOwnerBridgeRegistry.bridge = previous
        }
    }
}
