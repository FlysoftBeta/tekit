package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRulesTest {
    private val parent = 0
    private val mainUser = ProfileUser(
        userId = parent,
        managed = false,
        enabled = true,
        quietMode = false,
        initialized = true,
    )

    private fun managed(
        id: Int = 10,
        enabled: Boolean = true,
        quiet: Boolean = false,
        initialized: Boolean = true,
    ) = ProfileUser(id, managed = true, enabled = enabled, quietMode = quiet, initialized = initialized)

    @Test
    fun noManagedProfileCreates() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser),
            ownerKnown = true,
            owner = null,
            canCreate = true,
        )

        assertEquals(ProfileAction.CREATE, decision.action)
        assertNull(decision.conflict)
        assertTrue(decision.canCreate)
    }

    @Test
    fun noManagedProfileKeepsTheCapabilityItWasGiven() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser),
            ownerKnown = false,
            owner = null,
            canCreate = false,
        )

        assertEquals(ProfileAction.CREATE, decision.action)
        assertNull(decision.conflict)
        assertFalse(decision.canCreate)
    }

    @Test
    fun ownerlessEnabledProfileIsAdopted() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser, managed()),
            ownerKnown = true,
            owner = null,
            canCreate = false,
        )

        assertEquals(ProfileAction.ADOPT, decision.action)
        assertNull(decision.conflict)
    }

    @Test
    fun profileWithOwnerConflictsWithOwnerPresent() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser, managed()),
            ownerKnown = true,
            owner = "com.example.owner/.DeviceAdmin",
            canCreate = false,
        )

        assertEquals(ProfileAction.CONFLICT, decision.action)
        assertEquals(ProfileRules.CONFLICT_OWNER_PRESENT, decision.conflict)
    }

    @Test
    fun unknownOwnerIsAConflictAndNeverAnAbsentOwner() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser, managed()),
            ownerKnown = false,
            owner = null,
            canCreate = false,
        )

        assertEquals(ProfileAction.CONFLICT, decision.action)
        assertEquals(ProfileRules.CONFLICT_OWNER_UNKNOWN, decision.conflict)
        assertFalse(decision.action == ProfileAction.ADOPT)
    }

    @Test
    fun disabledProfileConflictsWithDisabled() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser, managed(enabled = false)),
            ownerKnown = true,
            owner = null,
            canCreate = false,
        )

        assertEquals(ProfileAction.CONFLICT, decision.action)
        assertEquals(ProfileRules.CONFLICT_DISABLED, decision.conflict)
    }

    @Test
    fun quietProfileConflictsWithQuiet() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser, managed(quiet = true)),
            ownerKnown = true,
            owner = null,
            canCreate = false,
        )

        assertEquals(ProfileAction.CONFLICT, decision.action)
        assertEquals(ProfileRules.CONFLICT_QUIET, decision.conflict)
    }

    @Test
    fun severalManagedProfilesConflictWithMultiple() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(mainUser, managed(id = 10), managed(id = 11)),
            ownerKnown = true,
            owner = null,
            canCreate = false,
        )

        assertEquals(ProfileAction.CONFLICT, decision.action)
        assertEquals(ProfileRules.CONFLICT_MULTIPLE, decision.conflict)
    }

    @Test
    fun aNonManagedProfileIsNotAProfileToAdopt() {
        val decision = ProfileRules.decide(
            parentUserId = parent,
            users = listOf(
                mainUser,
                ProfileUser(11, managed = false, enabled = true, quietMode = false, initialized = true),
            ),
            ownerKnown = true,
            owner = null,
            canCreate = true,
        )

        assertEquals(ProfileAction.CREATE, decision.action)
        assertNull(decision.conflict)
    }

    @Test
    fun flagsMapToTheProfileFacts() {
        val managedFlags = ProfileUser.FLAG_MANAGED_PROFILE or ProfileUser.FLAG_INITIALIZED
        val user = ProfileUser.fromFlags(10, managedFlags)

        assertTrue(user.managed)
        assertTrue(user.enabled)
        assertFalse(user.quietMode)
        assertTrue(user.initialized)

        val disabledQuiet = ProfileUser.fromFlags(
            11,
            ProfileUser.FLAG_MANAGED_PROFILE or ProfileUser.FLAG_DISABLED or ProfileUser.FLAG_QUIET_MODE,
        )
        assertTrue(disabledQuiet.managed)
        assertFalse(disabledQuiet.enabled)
        assertTrue(disabledQuiet.quietMode)
        assertFalse(disabledQuiet.initialized)
    }
}
