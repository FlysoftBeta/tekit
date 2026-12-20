package app.tekit

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RoleResolverTest {
    @Test
    fun `Main User with local management authority is Companion without a profile query`() {
        val role = RoleResolver.resolve(0, ::unexpectedQuery) {
            ManagementAuthority.companionAllowed(0) { true }
        }

        assertEquals(RuntimeRole.COMPANION, role)
    }

    @Test
    fun `denied or unavailable Main User management authority cannot start Companion`() {
        val checks = listOf<() -> Boolean>(
            { false },
            { throw SecurityException("owner query denied") },
            { throw IllegalStateException("policy service unavailable") },
            { throw IllegalStateException("user service unavailable") },
            { throw SecurityException("managed profile query denied") },
            { throw SecurityException("UID ownership query denied") },
            { throw SecurityException("VPN policy is unreadable") },
        )
        for (check in checks) {
            val role = RoleResolver.resolve(0, ::unexpectedQuery) {
                ManagementAuthority.companionAllowed(0, check)
            }
            assertEquals(RuntimeRole.UNSUPPORTED, role)
        }
    }

    @Test
    fun `the configured work profile in the main group with local management authority is Primary`() {
        val role = RoleResolver.resolve(
            10, { ManagementAuthority.primaryAllowed(10, { 10 }, { true }) }, ::unexpectedQuery,
        )
        assertEquals(RuntimeRole.PRIMARY, role)
    }

    @Test
    fun `both roles require the app to be the sole package for its UID`() {
        val packageName = "app.tekit"
        val otherPackage = "app.other"
        val uidPackages = listOf<Array<String>?>(
            null, emptyArray(), arrayOf(otherPackage), arrayOf(packageName, otherPackage),
        )

        fun resolve(userId: Int, packages: Array<String>?): RuntimeRole = RoleResolver.resolve(
            userId,
            primaryAllowed = {
                ManagementAuthority.primaryAllowed(userId, { 10 }) { exclusivelyOwnsUid(packageName, packages) }
            },
            companionAllowed = {
                ManagementAuthority.companionAllowed(userId) { exclusivelyOwnsUid(packageName, packages) }
            },
        )

        assertEquals(RuntimeRole.COMPANION, resolve(0, arrayOf(packageName)))
        assertEquals(RuntimeRole.PRIMARY, resolve(10, arrayOf(packageName)))
        for (packages in uidPackages) {
            assertEquals(RuntimeRole.UNSUPPORTED, resolve(0, packages))
            assertEquals(RuntimeRole.UNSUPPORTED, resolve(10, packages))
        }
    }

    @Test
    fun `an unavailable invalid or different profile pointer cannot grant Primary`() {
        for (pointer in listOf(null, "010", "11")) {
            val role = RoleResolver.resolve(
                10,
                primaryAllowed = {
                    ManagementAuthority.primaryAllowed(
                        10,
                        { Endpoints.parseManagedProfileUserId(pointer) },
                        ::unexpectedQuery,
                    )
                },
                companionAllowed = ::unexpectedQuery,
            )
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
    fun `a non Main User cannot pass Companion authority checks`() {
        assertFalse(ManagementAuthority.companionAllowed(10, ::unexpectedQuery))
    }

    @Test
    fun `denied or unavailable work profile authority cannot be Primary`() {
        val checks = listOf<() -> Boolean>(
            { false },
            { throw SecurityException("profile group query denied") },
            { throw SecurityException("managed profile query denied") },
            { throw SecurityException("UID ownership query denied") },
            { throw IllegalStateException("user service unavailable") },
            { throw SecurityException("profile owner denied") },
            { throw SecurityException("VPN policy is unreadable") },
        )
        for (check in checks) {
            val role = RoleResolver.resolve(
                10,
                { ManagementAuthority.primaryAllowed(10, { 10 }, check) },
                ::unexpectedQuery,
            )
            assertEquals(RuntimeRole.UNSUPPORTED, role)
        }
    }

    private fun unexpectedQuery(): Boolean = throw AssertionError("must not check an unrelated authority")
}
