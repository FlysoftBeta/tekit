package app.tekit.ui

import app.tekit.ManagementAuthority
import app.tekit.RoleResolver
import app.tekit.RuntimeRole
import app.tekit.verifyManagementAuthority
import org.junit.Assert.assertEquals
import org.junit.Test

class ManagementUiAccessTest {
    @Test
    fun `the launcher, console and Primary Dock move to reinstall status when authority is lost`() {
        for (entry in listOf(ProductUiEntry.LAUNCHER, ProductUiEntry.PRIMARY, ProductUiEntry.DOCK)) {
            var authorized = true
            fun access() = entry.access(RuntimeRole.PRIMARY, { authorized }, ::unexpectedQuery)

            assertEquals(ManagementUiAccess.ALLOWED, access())
            authorized = false
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
        }
    }

    @Test
    fun `the launcher, console and Primary Dock recheck the configured profile`() {
        for (entry in listOf(ProductUiEntry.LAUNCHER, ProductUiEntry.PRIMARY, ProductUiEntry.DOCK)) {
            var managedProfileUser: Int? = 10
            fun access() = entry.access(
                RuntimeRole.PRIMARY,
                primaryAllowed = { ManagementAuthority.primaryAllowed(10, { managedProfileUser }, { true }) },
                mainUserAllowed = ::unexpectedQuery,
            )

            assertEquals(ManagementUiAccess.ALLOWED, access())
            managedProfileUser = 11
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
            managedProfileUser = null
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
        }
    }

    @Test
    fun `Primary sharing rechecks selection and work profile authority`() {
        var managedProfileUser: Int? = 10
        var authorized = true
        var ownerQueries = 0
        fun access(entry: ProductUiEntry): ManagementUiAccess {
            val sharingRole = RoleResolver.resolve(10, { true }) {
                ownerQueries++
                authorized
            }
            return entry.access(
                sharingRole,
                primaryAllowed = { ManagementAuthority.isSelectedProfile(10) { managedProfileUser } },
                mainUserAllowed = ::unexpectedQuery,
            )
        }

        assertEquals(ManagementUiAccess.ALLOWED, access(ProductUiEntry.STATUS_SHARING))
        assertEquals(1, ownerQueries)
        assertEquals(ManagementUiAccess.CLOSE, access(ProductUiEntry.STATUS_SHARING_RECEIVER))
        assertEquals(2, ownerQueries)
        managedProfileUser = 11
        assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access(ProductUiEntry.STATUS_SHARING))
        managedProfileUser = null
        assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access(ProductUiEntry.STATUS_SHARING))
        managedProfileUser = 10
        authorized = false
        assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access(ProductUiEntry.STATUS_SHARING))
        assertEquals(5, ownerQueries)
    }

    @Test
    fun `a failed Android authority query only allows reinstall status`() {
        val access = ProductUiEntry.PRIMARY.access(
            RuntimeRole.PRIMARY,
            primaryAllowed = { verifyManagementAuthority { throw SecurityException("owner rejected") } },
            mainUserAllowed = ::unexpectedQuery,
        )
        assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access)
    }

    @Test
    fun `Companion launcher, Dock and VPN move to reinstall status when local authority is lost`() {
        for (entry in listOf(ProductUiEntry.LAUNCHER, ProductUiEntry.DOCK, ProductUiEntry.COMPANION_VPN)) {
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
    fun `Companion sharing checks Main User management authority`() {
        val sharingRole = RoleResolver.resolve(0, ::unexpectedQuery, ::unexpectedQuery)
        for (entry in listOf(ProductUiEntry.STATUS_SHARING, ProductUiEntry.STATUS_SHARING_RECEIVER)) {
            assertEquals(ManagementUiAccess.REINSTALL_COMPANION, entry.access(sharingRole, ::unexpectedQuery) { false })
            assertEquals(ManagementUiAccess.ALLOWED, entry.access(sharingRole, ::unexpectedQuery) { true })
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
        for (entry in ProductUiEntry.entries) {
            assertEquals(
                ManagementUiAccess.REINSTALL_PRIMARY,
                entry.access(RuntimeRole.UNSUPPORTED, ::unexpectedQuery, ::unexpectedQuery),
            )
        }
    }

    private fun unexpectedQuery(): Boolean = throw AssertionError("This entry must not query that authority")
}
