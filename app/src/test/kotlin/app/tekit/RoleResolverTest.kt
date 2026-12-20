package app.tekit

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RoleResolverTest {
    @Test
    fun `Main User is Companion without a profile or owner query`() {
        val role = RoleResolver.resolve(0, ::unexpectedQuery, ::unexpectedQuery)

        assertEquals(RuntimeRole.COMPANION, role)
    }

    @Test
    fun `the configured work profile in the main group with local management authority is Primary`() {
        val role = RoleResolver.resolve(10, { true }) {
            ManagementAuthority.primaryAllowed(10, { 10 }, { true })
        }
        assertEquals(RuntimeRole.PRIMARY, role)
    }

    @Test
    fun `an unavailable invalid or different profile pointer cannot grant Primary`() {
        for (pointer in listOf(null, "010", "11")) {
            val role = RoleResolver.resolve(10, { true }) {
                ManagementAuthority.primaryAllowed(
                    10,
                    { Endpoints.parseManagedProfileUserId(pointer) },
                    ::unexpectedQuery,
                )
            }
            assertEquals("pointer = $pointer", RuntimeRole.UNSUPPORTED, role)
        }
    }

    @Test
    fun `Main User cannot pass Primary authority checks`() {
        val allowed = ManagementAuthority.primaryAllowed(
            0,
            { throw AssertionError("must not read pointer") },
            ::unexpectedQuery,
        )
        assertFalse(allowed)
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
        val noAuthority = RoleResolver.resolve(10, { true }) {
            ManagementAuthority.primaryAllowed(10, { 10 }, { false })
        }
        assertEquals(RuntimeRole.UNSUPPORTED, noAuthority)
        assertEquals(RuntimeRole.UNSUPPORTED, RoleResolver.resolve(10, { true }) {
            throw SecurityException("profile owner denied")
        })
    }

    private fun unexpectedQuery(): Boolean = throw AssertionError("must not check an unrelated authority")
}
