package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

class RoleResolverTest {
    @Test
    fun `Main User is Companion without a profile or owner query`() {
        val role = RoleResolver.resolve(0, ::unexpectedQuery, ::unexpectedQuery)

        assertEquals(RuntimeRole.COMPANION, role)
    }

    @Test
    fun `a work profile in the main group with local management authority is Primary`() {
        assertEquals(RuntimeRole.PRIMARY, RoleResolver.resolve(10, { true }, { true }))
    }

    @Test
    fun `an unrelated profile or a failed profile query cannot be Primary`() {
        val profileChecks = listOf<() -> Boolean>(
            { false },
            { throw SecurityException("profile query denied") },
            { throw IllegalStateException("user service unavailable") },
        )
        for (profileCheck in profileChecks) {
            val role = RoleResolver.resolve(10, profileCheck, ::unexpectedQuery)
            assertEquals(RuntimeRole.UNSUPPORTED, role)
        }
    }

    @Test
    fun `denied or unavailable work profile authority cannot be Primary`() {
        assertEquals(RuntimeRole.UNSUPPORTED, RoleResolver.resolve(10, { true }, { false }))
        assertEquals(RuntimeRole.UNSUPPORTED, RoleResolver.resolve(10, { true }) {
            throw SecurityException("profile owner denied")
        })
    }

    private fun unexpectedQuery(): Boolean = throw AssertionError("must not check an unrelated authority")
}
