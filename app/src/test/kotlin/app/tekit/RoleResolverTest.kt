package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

class RoleResolverTest {
    private data class Case(
        val name: String,
        val userId: Int,
        val profileCount: Int?,
        val expected: RuntimeRole,
    )

    @Test
    fun `roles follow the profile table`() {
        val cases = listOf(
            Case("user0 without profile query", 0, null, RuntimeRole.COMPANION),
            Case("user0 with only the main profile", 0, 1, RuntimeRole.COMPANION),
            Case("user0 with a managed profile", 0, 2, RuntimeRole.COMPANION),
            Case("user10 without profile query", 10, null, RuntimeRole.PRIMARY),
            Case("user10 with only its own profile", 10, 1, RuntimeRole.UNSUPPORTED),
            Case("user10 with a managed profile", 10, 2, RuntimeRole.PRIMARY),
        )

        for (case in cases) {
            assertEquals(
                case.name,
                case.expected,
                RoleResolver.resolve(case.userId, case.profileCount),
            )
        }
    }
}
