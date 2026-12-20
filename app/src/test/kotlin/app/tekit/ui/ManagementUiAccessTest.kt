package app.tekit.ui

import app.tekit.RoleResolver
import app.tekit.RuntimeRole
import app.tekit.verifyManagementAuthority
import org.junit.Assert.assertEquals
import org.junit.Test

class ManagementUiAccessTest {
    @Test
    fun `every Primary product entry moves to reinstall status when authority is lost`() {
        for (entry in listOf(ProductUiEntry.PRIMARY, ProductUiEntry.DOCK, ProductUiEntry.STATUS_SHARING)) {
            var authorized = true
            fun access() = entry.access(RuntimeRole.PRIMARY, { authorized }, ::unexpectedQuery)

            assertEquals(ManagementUiAccess.ALLOWED, access())
            authorized = false
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
        }
    }

    @Test
    fun `a failed Android authority query only allows reinstall status`() {
        val access = ProductUiEntry.PRIMARY.access(
            RuntimeRole.PRIMARY,
            primaryAllowed = { verifyManagementAuthority { throw SecurityException("owner rejected") } },
            mainUserVpnAllowed = ::unexpectedQuery,
        )
        assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access)
    }

    @Test
    fun `Companion product entry moves to reinstall status when local authority is lost`() {
        for (entry in listOf(
            ProductUiEntry.DOCK, ProductUiEntry.COMPANION_VPN, ProductUiEntry.STATUS_SHARING,
            ProductUiEntry.STATUS_SHARING_CONSENT,
        )) {
            assertEquals(
                ManagementUiAccess.REINSTALL_COMPANION,
                entry.access(RuntimeRole.COMPANION, ::unexpectedQuery, { false }),
            )
            assertEquals(
                ManagementUiAccess.ALLOWED,
                entry.access(RuntimeRole.COMPANION, ::unexpectedQuery, { true }),
            )
        }
    }

    @Test
    fun `Main User resolves to Companion and all product entries require local management authority`() {
        val role = RoleResolver.resolve(0, ::unexpectedQuery, ::unexpectedQuery)
        assertEquals(RuntimeRole.COMPANION, role)
        for (entry in ProductUiEntry.entries) {
            assertEquals(
                ManagementUiAccess.REINSTALL_COMPANION,
                entry.access(role, ::unexpectedQuery, { false }),
            )
            assertEquals(
                ManagementUiAccess.REINSTALL_COMPANION,
                entry.access(role, ::unexpectedQuery) {
                    verifyManagementAuthority { throw SecurityException("owner query denied") }
                },
            )
        }
    }

    @Test
    fun `the console and Companion VPN are limited to their own roles`() {
        assertEquals(
            ManagementUiAccess.CLOSE,
            ProductUiEntry.PRIMARY.access(RuntimeRole.COMPANION, ::unexpectedQuery, { true }),
        )
        assertEquals(
            ManagementUiAccess.CLOSE,
            ProductUiEntry.COMPANION_VPN.access(RuntimeRole.PRIMARY, { true }, ::unexpectedQuery),
        )
        assertEquals(
            ManagementUiAccess.CLOSE,
            ProductUiEntry.STATUS_SHARING_CONSENT.access(RuntimeRole.PRIMARY, { true }, ::unexpectedQuery),
        )
        for (entry in ProductUiEntry.entries) {
            assertEquals(
                ManagementUiAccess.REINSTALL_PRIMARY,
                entry.access(RuntimeRole.UNSUPPORTED, ::unexpectedQuery, ::unexpectedQuery),
            )
        }
    }

    private fun unexpectedQuery(): Boolean = error("This entry must not query that authority")
}
