package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompanionOwnerLookupTest {
    @Test
    fun returnsTheOwnerOfASuccessfulLookup() {
        val lookup = CompanionOwnerLookup(fetch = { query ->
            assertEquals(CompanionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443), query)
            "com.example.app"
        })

        assertEquals(
            "com.example.app",
            lookup.lookup(CompanionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443)),
        )
    }

    @Test
    fun aFailedLookupAnswersUnknown() {
        val failures = mutableListOf<Throwable>()
        val lookup = CompanionOwnerLookup(
            fetch = { throw IllegalStateException("provider failed") },
            onFailure = { failures += it },
        )

        assertNull(lookup.lookup(CompanionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443)))
        assertEquals(1, failures.size)
    }

    @Test
    fun aMissingOrBlankOwnerAnswersUnknown() {
        for (owner in listOf(null, "", " ")) {
            val lookup = CompanionOwnerLookup(fetch = { owner })

            assertNull(lookup.lookup(CompanionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443)))
        }
    }

    @Test
    fun aQueryRequiresAddressesAndValidPorts() {
        assertEquals(
            CompanionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443),
            companionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443),
        )
        assertNull(companionOwnerQuery(6, null, 40000, "10.0.0.2", 443))
        assertNull(companionOwnerQuery(6, " ", 40000, "10.0.0.2", 443))
        assertNull(companionOwnerQuery(6, "10.0.0.1", -1, "10.0.0.2", 443))
        assertNull(companionOwnerQuery(6, "10.0.0.1", 40000, null, 443))
        assertNull(companionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 65536))
    }

    @Test
    fun aQueryCarriesTheBridgeExtras() {
        val extras = CompanionOwnerQuery(6, "10.0.0.1", 40000, "10.0.0.2", 443).extras()

        assertEquals(
            mapOf(
                Endpoints.BRIDGE_EXTRA_OWNER_PROTOCOL to 6,
                Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_IP to "10.0.0.1",
                Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_PORT to 40000,
                Endpoints.BRIDGE_EXTRA_OWNER_TARGET_IP to "10.0.0.2",
                Endpoints.BRIDGE_EXTRA_OWNER_TARGET_PORT to 443,
            ),
            extras,
        )
    }

    @Test
    fun theOwnerBridgeUsesTheWireNames() {
        assertEquals("resolveOwner", Endpoints.BRIDGE_METHOD_RESOLVE_OWNER)
        assertEquals("protocol", Endpoints.BRIDGE_EXTRA_OWNER_PROTOCOL)
        assertEquals("sourceIp", Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_IP)
        assertEquals("sourcePort", Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_PORT)
        assertEquals("targetIp", Endpoints.BRIDGE_EXTRA_OWNER_TARGET_IP)
        assertEquals("targetPort", Endpoints.BRIDGE_EXTRA_OWNER_TARGET_PORT)
        assertEquals("owner", Endpoints.BRIDGE_REPLY_OWNER)
    }
}
