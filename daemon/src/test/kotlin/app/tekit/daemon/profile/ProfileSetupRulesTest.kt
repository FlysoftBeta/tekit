package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileSetupRulesTest {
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
    ) = ProfileUser(
        userId = id,
        managed = true,
        enabled = enabled,
        quietMode = quiet,
        initialized = true,
    )

    private fun decide(users: List<ProfileUser>, marker: String?) =
        ProfileSetupRules.decide(parent, users, marker)

    @Test
    fun `no marker and no managed profile creates`() {
        val decision = decide(listOf(mainUser), marker = null)

        assertEquals(ProfileSetupAction.CREATE, decision.action)
        assertNull(decision.userId)
        assertNull(decision.conflict)
    }

    @Test
    fun `no marker with an existing managed profile conflicts`() {
        val decision = decide(listOf(mainUser, managed()), marker = null)

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(
            ProfileSetupRules.CONFLICT_EXISTING_WITHOUT_MARKER,
            decision.conflict,
        )
        assertNull(decision.userId)
    }

    @Test
    fun `no marker with a disabled managed profile still conflicts`() {
        val decision = decide(listOf(mainUser, managed(enabled = false)), marker = null)

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(
            ProfileSetupRules.CONFLICT_EXISTING_WITHOUT_MARKER,
            decision.conflict,
        )
    }

    @Test
    fun `a valid marker naming the enabled non-quiet profile adopts it`() {
        val decision = decide(listOf(mainUser, managed(id = 10)), marker = "10")

        assertEquals(ProfileSetupAction.ADOPT, decision.action)
        assertEquals(10, decision.userId)
        assertNull(decision.conflict)
    }

    @Test
    fun `a valid marker without a managed profile conflicts`() {
        val decision = decide(listOf(mainUser), marker = "10")

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(ProfileSetupRules.CONFLICT_PROFILE_MISSING, decision.conflict)
    }

    @Test
    fun `a marker naming another managed profile conflicts`() {
        val decision = decide(listOf(mainUser, managed(id = 11)), marker = "10")

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(ProfileSetupRules.CONFLICT_PROFILE_MISMATCH, decision.conflict)
    }

    @Test
    fun `several managed profiles conflict even when the marker matches one`() {
        val decision = decide(
            listOf(mainUser, managed(id = 10), managed(id = 11)),
            marker = "10",
        )

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(ProfileSetupRules.CONFLICT_MULTIPLE, decision.conflict)
    }

    @Test
    fun `a disabled profile is not adopted`() {
        val decision = decide(listOf(mainUser, managed(enabled = false)), marker = "10")

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(ProfileSetupRules.CONFLICT_DISABLED, decision.conflict)
    }

    @Test
    fun `a quiet profile is not adopted`() {
        val decision = decide(listOf(mainUser, managed(quiet = true)), marker = "10")

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(ProfileSetupRules.CONFLICT_QUIET, decision.conflict)
    }

    @Test
    fun `a non-managed user with the marker id is not a profile to adopt`() {
        val ordinaryUser = ProfileUser(
            userId = 10,
            managed = false,
            enabled = true,
            quietMode = false,
            initialized = true,
        )
        val decision = decide(listOf(mainUser, ordinaryUser), marker = "10")

        assertEquals(ProfileSetupAction.CONFLICT, decision.action)
        assertEquals(ProfileSetupRules.CONFLICT_PROFILE_MISSING, decision.conflict)
    }

    @Test
    fun `invalid markers conflict without being repaired`() {
        val invalidMarkers = listOf("", " ", "abc", "0", "-1", "100000", " 10", "10 ")
        for (marker in invalidMarkers) {
            val decision = decide(listOf(mainUser), marker)

            assertEquals(marker, ProfileSetupAction.CONFLICT, decision.action)
            assertEquals(marker, ProfileSetupRules.CONFLICT_MARKER_INVALID, decision.conflict)
        }
    }

    @Test
    fun `marker and user ids stay within the user range`() {
        assertEquals(1, ProfileSetupRules.parseMarker("1"))
        assertEquals(99_999, ProfileSetupRules.parseMarker("99999"))
        assertNull(ProfileSetupRules.parseMarker(null))
        assertNull(ProfileSetupRules.parseMarker("0"))
        assertNull(ProfileSetupRules.parseMarker("-1"))
        assertNull(ProfileSetupRules.parseMarker("100000"))
        assertNull(ProfileSetupRules.parseMarker("abc"))

        assertTrue(ProfileSetupRules.isValidUserId(1))
        assertTrue(ProfileSetupRules.isValidUserId(99_999))
        assertFalse(ProfileSetupRules.isValidUserId(0))
        assertFalse(ProfileSetupRules.isValidUserId(-1))
        assertFalse(ProfileSetupRules.isValidUserId(100_000))
    }
}
