package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedProfileDeleteRulesTest {
    private val mainUser = ProfileUser(
        userId = 0,
        managed = false,
        enabled = true,
        quietMode = false,
        initialized = true,
    )

    private fun managed(id: Int = 10) = ProfileUser(
        userId = id,
        managed = true,
        enabled = true,
        quietMode = false,
        initialized = true,
    )

    @Test
    fun aManagedTargetIsDeletedAndItsMarkerIsCleared() {
        val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser, managed()), "10")

        assertEquals(ManagedProfileDeleteAction.DELETE, plan.action)
        assertEquals(10, plan.profileUserId)
        assertTrue(plan.clearMarker)
        assertTrue(plan.exitAfter)
        assertNull(plan.reason)
    }

    @Test
    fun aManagedTargetWithoutItsMarkerIsStillDeleted() {
        val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser, managed()), null)

        assertEquals(ManagedProfileDeleteAction.DELETE, plan.action)
        assertFalse(plan.clearMarker)
        assertTrue(plan.exitAfter)
    }

    @Test
    fun anotherProfilesMarkerIsKept() {
        for (marker in listOf("11", "not-a-user", "")) {
            val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser, managed()), marker)

            assertEquals(marker, ManagedProfileDeleteAction.DELETE, plan.action)
            assertFalse(marker, plan.clearMarker)
        }
    }

    @Test
    fun anAbsentTargetIsAlreadyDeletedAndItsMarkerIsCleared() {
        val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser), "10")

        assertEquals(ManagedProfileDeleteAction.ALREADY_ABSENT, plan.action)
        assertTrue(plan.clearMarker)
        assertTrue(plan.exitAfter)
    }

    @Test
    fun anAbsentTargetWithoutItsMarkerIsAlreadyDeleted() {
        val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser), null)

        assertEquals(ManagedProfileDeleteAction.ALREADY_ABSENT, plan.action)
        assertFalse(plan.clearMarker)
        assertTrue(plan.exitAfter)
    }

    @Test
    fun aMainTargetDeletesTheMarkerNamedManagedProfileWithoutExiting() {
        val plan = ManagedProfileDeleteRules.decide(0, listOf(mainUser, managed()), "10")

        assertEquals(ManagedProfileDeleteAction.DELETE, plan.action)
        assertEquals(10, plan.profileUserId)
        assertTrue(plan.clearMarker)
        assertFalse(plan.exitAfter)
    }

    @Test
    fun aMainTargetWithAStaleMarkerIsIdempotentAndClearsIt() {
        for (marker in listOf("10", "12", "not-a-user")) {
            val plan = ManagedProfileDeleteRules.decide(
                0,
                listOf(mainUser, managed(id = 11)),
                marker,
            )

            assertEquals(marker, ManagedProfileDeleteAction.ALREADY_ABSENT, plan.action)
            assertTrue(marker, plan.clearMarker)
            assertFalse(marker, plan.exitAfter)
        }
    }

    @Test
    fun aMainTargetWithAStaleMarkerNeverDeletesAnotherManagedProfile() {
        val plan = ManagedProfileDeleteRules.decide(0, listOf(mainUser, managed()), "11")

        assertEquals(ManagedProfileDeleteAction.ALREADY_ABSENT, plan.action)
        assertNull(plan.profileUserId)
        assertTrue(plan.clearMarker)
    }

    @Test
    fun aMainTargetWithoutAMarkerIsIdempotentAndNonDestructive() {
        val plan = ManagedProfileDeleteRules.decide(0, listOf(mainUser, managed()), null)

        assertEquals(ManagedProfileDeleteAction.ALREADY_ABSENT, plan.action)
        assertNull(plan.profileUserId)
        assertFalse(plan.clearMarker)
        assertFalse(plan.exitAfter)
    }

    @Test
    fun aMainTargetMarkerNamingANonManagedUserIsStale() {
        val secondary = ProfileUser(
            userId = 11,
            managed = false,
            enabled = true,
            quietMode = false,
            initialized = true,
        )

        val plan = ManagedProfileDeleteRules.decide(0, listOf(mainUser, secondary), "11")

        assertEquals(ManagedProfileDeleteAction.ALREADY_ABSENT, plan.action)
        assertNull(plan.profileUserId)
        assertTrue(plan.clearMarker)
    }

    @Test
    fun aTargetThatIsNotAManagedProfileIsRefused() {
        val secondary = ProfileUser(
            userId = 11,
            managed = false,
            enabled = true,
            quietMode = false,
            initialized = true,
        )

        val plan = ManagedProfileDeleteRules.decide(11, listOf(mainUser, secondary), "11")

        assertEquals(ManagedProfileDeleteAction.REFUSE, plan.action)
        assertTrue(plan.reason.orEmpty().contains("not a managed profile"))
        assertFalse(plan.clearMarker)
    }

    @Test
    fun anInvalidTargetUserIsRefused() {
        val plan = ManagedProfileDeleteRules.decide(-1, listOf(mainUser), "-1")

        assertEquals(ManagedProfileDeleteAction.REFUSE, plan.action)
        assertFalse(plan.clearMarker)
    }

    @Test
    fun onlyTheTargetProfileIsDeletedWhenAnotherManagedProfileExists() {
        val plan = ManagedProfileDeleteRules.decide(
            10,
            listOf(mainUser, managed(id = 10), managed(id = 11)),
            "10",
        )

        assertEquals(ManagedProfileDeleteAction.DELETE, plan.action)
        assertTrue(plan.clearMarker)
    }
}
