package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileOwnersTest {
    @Test
    fun aSuccessfulLocalAnswerIsFinal() {
        val localNoOwner = ProfileOwners.known(null)
        val localOwner = ProfileOwners.known("com.example.owner/.Admin")
        val bridge = ProfileOwners.known("com.example.other/.Admin")

        assertEquals(localNoOwner, ProfileOwners.resolve(localNoOwner, bridge))
        assertEquals(localOwner, ProfileOwners.resolve(localOwner, bridge))
    }

    @Test
    fun aFailedLocalQueryFallsBackToTheApp() {
        val bridge = ProfileOwners.known("com.example.owner/.Admin")

        assertEquals(bridge, ProfileOwners.resolve(ProfileOwners.unknown(), bridge))
    }

    @Test
    fun twoFailedQueriesStayUnknown() {
        val result = ProfileOwners.resolve(ProfileOwners.unknown(), ProfileOwners.unknown())

        assertFalse(result.ownerKnown)
        assertNull(result.owner)
    }

    @Test
    fun bridgeReplySeparatesNoOwnerFromAFailedQuery() {
        val noOwner = ProfileOwners.fromBridgeReply(ownerKnown = true, owner = null)
        assertTrue(noOwner.ownerKnown)
        assertNull(noOwner.owner)

        val owner = ProfileOwners.fromBridgeReply(
            ownerKnown = true,
            owner = "com.example.owner/.Admin",
        )
        assertTrue(owner.ownerKnown)
        assertEquals("com.example.owner/.Admin", owner.owner)

        val failed = ProfileOwners.fromBridgeReply(ownerKnown = false, owner = "com.example.owner/.Admin")
        assertFalse(failed.ownerKnown)
        assertNull(failed.owner)

        val missingKey = ProfileOwners.fromBridgeReply(ownerKnown = null, owner = null)
        assertFalse(missingKey.ownerKnown)
    }

    @Test
    fun aBlankOwnerIsNotAnOwner() {
        val result = ProfileOwners.known("  ")

        assertTrue(result.ownerKnown)
        assertNull(result.owner)
    }
}
