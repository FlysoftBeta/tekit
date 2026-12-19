package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedProfileDeleteRulesTest {
    private val mainUser = ProfileUser(userId = 0, managed = false)

    private fun managed(id: Int = 10) = ProfileUser(userId = id, managed = true)

    @Test
    fun aManagedTargetIsSelectedForDeletion() {
        val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser, managed()))

        assertEquals(ManagedProfileDeleteAction.DELETE, plan.action)
        assertEquals(10, plan.profileUserId)
        assertNull(plan.reason)
    }

    @Test
    fun onlyValidMarkersForTheTargetMatch() {
        assertTrue(ManagedProfileDeleteRules.markerNames("10", 10))
        assertTrue(ManagedProfileDeleteRules.markerNames("010", 10))
        val maxUserId = Endpoints.MAX_USER_ID
        assertTrue(ManagedProfileDeleteRules.markerNames(maxUserId.toString(), maxUserId))
        assertFalse(ManagedProfileDeleteRules.markerNames("0", 0))
        val outOfRange = maxUserId + 1
        assertFalse(ManagedProfileDeleteRules.markerNames(outOfRange.toString(), outOfRange))
        for (marker in listOf("11", "not-a-user", " 10", "", null)) {
            assertFalse(ManagedProfileDeleteRules.markerNames(marker, 10))
        }
    }

    @Test
    fun aTargetMissingFromTheParentProfileListRequiresAbsenceConfirmation() {
        val plan = ManagedProfileDeleteRules.decide(10, listOf(mainUser))

        assertEquals(ManagedProfileDeleteAction.CHECK_ABSENCE, plan.action)
    }

    @Test
    fun theMainUserIsRefused() {
        val plan = ManagedProfileDeleteRules.decide(0, listOf(mainUser, managed()))

        assertEquals(ManagedProfileDeleteAction.REFUSE, plan.action)
        assertNull(plan.profileUserId)
    }

    @Test
    fun aNonManagedTargetIsRefused() {
        val secondary = ProfileUser(userId = 11, managed = false)

        val plan = ManagedProfileDeleteRules.decide(11, listOf(mainUser, secondary))

        assertEquals(ManagedProfileDeleteAction.REFUSE, plan.action)
        assertTrue(plan.reason.orEmpty().contains("not a managed profile"))
    }

    @Test
    fun anInvalidTargetUserIsRefused() {
        val plan = ManagedProfileDeleteRules.decide(-1, listOf(mainUser))

        assertEquals(ManagedProfileDeleteAction.REFUSE, plan.action)
        assertNull(plan.profileUserId)
    }

    @Test
    fun onlyTheTargetProfileIsDeletedWhenAnotherManagedProfileExists() {
        val plan = ManagedProfileDeleteRules.decide(
            10,
            listOf(mainUser, managed(id = 10), managed(id = 11)),
        )

        assertEquals(ManagedProfileDeleteAction.DELETE, plan.action)
        assertEquals(10, plan.profileUserId)
    }
}
