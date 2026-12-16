package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

class RoleResolverTest {
    private data class Case(
        val name: String,
        val userId: Int,
        val phase: ProfileJournalPhase,
        val profileCount: Int?,
        val expected: RuntimeRole,
    )

    @Test
    fun `roles follow the migration table`() {
        val cases = listOf(
            Case("user0 none without profile query", 0, ProfileJournalPhase.NONE, null, RuntimeRole.CONSOLE),
            Case("user0 none with only the main profile", 0, ProfileJournalPhase.NONE, 1, RuntimeRole.CONSOLE),
            Case("user0 none with a managed profile", 0, ProfileJournalPhase.NONE, 2, RuntimeRole.COMPANION),
            Case("user0 prepared without profile query", 0, ProfileJournalPhase.PREPARED, null, RuntimeRole.CONSOLE),
            Case("user0 prepared with only the main profile", 0, ProfileJournalPhase.PREPARED, 1, RuntimeRole.CONSOLE),
            Case("user0 prepared with a managed profile", 0, ProfileJournalPhase.PREPARED, 2, RuntimeRole.CONSOLE),
            Case(
                "user0 activation requested without profile query",
                0,
                ProfileJournalPhase.ACTIVATION_REQUESTED,
                null,
                RuntimeRole.COMPANION,
            ),
            Case(
                "user0 activation requested with only the main profile",
                0,
                ProfileJournalPhase.ACTIVATION_REQUESTED,
                1,
                RuntimeRole.COMPANION,
            ),
            Case(
                "user0 activation requested with a managed profile",
                0,
                ProfileJournalPhase.ACTIVATION_REQUESTED,
                2,
                RuntimeRole.COMPANION,
            ),
            Case("user0 handed off without profile query", 0, ProfileJournalPhase.HANDED_OFF, null, RuntimeRole.COMPANION),
            Case("user0 handed off with only the main profile", 0, ProfileJournalPhase.HANDED_OFF, 1, RuntimeRole.COMPANION),
            Case("user0 handed off with a managed profile", 0, ProfileJournalPhase.HANDED_OFF, 2, RuntimeRole.COMPANION),
            Case("user10 none without profile query", 10, ProfileJournalPhase.NONE, null, RuntimeRole.PRIMARY),
            Case("user10 none with only its own profile", 10, ProfileJournalPhase.NONE, 1, RuntimeRole.UNSUPPORTED),
            Case("user10 none with a managed profile", 10, ProfileJournalPhase.NONE, 2, RuntimeRole.PRIMARY),
            Case("user10 prepared without profile query", 10, ProfileJournalPhase.PREPARED, null, RuntimeRole.PRIMARY),
            Case(
                "user10 prepared with only its own profile",
                10,
                ProfileJournalPhase.PREPARED,
                1,
                RuntimeRole.UNSUPPORTED,
            ),
            Case("user10 prepared with a managed profile", 10, ProfileJournalPhase.PREPARED, 2, RuntimeRole.PRIMARY),
            Case(
                "user10 activation requested without profile query",
                10,
                ProfileJournalPhase.ACTIVATION_REQUESTED,
                null,
                RuntimeRole.PRIMARY,
            ),
            Case(
                "user10 activation requested with only its own profile",
                10,
                ProfileJournalPhase.ACTIVATION_REQUESTED,
                1,
                RuntimeRole.UNSUPPORTED,
            ),
            Case(
                "user10 activation requested with a managed profile",
                10,
                ProfileJournalPhase.ACTIVATION_REQUESTED,
                2,
                RuntimeRole.PRIMARY,
            ),
            Case("user10 handed off without profile query", 10, ProfileJournalPhase.HANDED_OFF, null, RuntimeRole.PRIMARY),
            Case(
                "user10 handed off with only its own profile",
                10,
                ProfileJournalPhase.HANDED_OFF,
                1,
                RuntimeRole.UNSUPPORTED,
            ),
            Case("user10 handed off with a managed profile", 10, ProfileJournalPhase.HANDED_OFF, 2, RuntimeRole.PRIMARY),
        )

        for (case in cases) {
            assertEquals(
                case.name,
                case.expected,
                RoleResolver.resolve(case.userId, case.phase, case.profileCount),
            )
        }
    }
}
