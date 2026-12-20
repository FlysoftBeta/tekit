package app.tekit.ui

import app.tekit.ManagementAuthority
import org.junit.Assert.assertEquals
import org.junit.Test

class ManagementUiAccessTest {
    @Test
    fun `all denied entries show reinstall guidance for their Android user`() {
        val checks = listOf<() -> Boolean>(
            { false },
            { throw SecurityException("owner query denied") },
        )
        for (entry in ProductUiEntry.entries) {
            for (check in checks) {
                assertEquals(entry.name, ManagementUiAccess.REINSTALL_COMPANION, entry.access(0, check))
                assertEquals(entry.name, ManagementUiAccess.REINSTALL_PRIMARY, entry.access(10, check))
            }
        }
    }

    @Test
    fun `Primary entries recheck the configured profile and local management authority`() {
        val entries = ProductUiEntry.entries - setOf(ProductUiEntry.COMPANION_VPN, ProductUiEntry.STATUS_SHARING_RECEIVER)
        for (entry in entries) {
            var managedProfileUser: Int? = 10
            var authorized = true
            fun access() = entry.access(10) {
                ManagementAuthority.primaryAllowed(10, { managedProfileUser }, { authorized })
            }

            assertEquals(ManagementUiAccess.ALLOWED, access())
            managedProfileUser = 11
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
            managedProfileUser = null
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
            managedProfileUser = 10
            authorized = false
            assertEquals(ManagementUiAccess.REINSTALL_PRIMARY, access())
        }
    }

    @Test
    fun `Companion entries recheck local management authority`() {
        for (entry in ProductUiEntry.entries - ProductUiEntry.PRIMARY) {
            var authorized = true
            fun access() = entry.access(0) { ManagementAuthority.companionAllowed(0) { authorized } }

            assertEquals(ManagementUiAccess.ALLOWED, access())
            authorized = false
            assertEquals(ManagementUiAccess.REINSTALL_COMPANION, access())
        }
    }

    @Test
    fun `authorized entries close when opened in the wrong Android user`() {
        assertEquals(ManagementUiAccess.CLOSE, ProductUiEntry.PRIMARY.access(0) { true })
        assertEquals(ManagementUiAccess.CLOSE, ProductUiEntry.COMPANION_VPN.access(10) { true })
        assertEquals(ManagementUiAccess.CLOSE, ProductUiEntry.STATUS_SHARING_RECEIVER.access(10) { true })
        assertEquals(ManagementUiAccess.ALLOWED, ProductUiEntry.STATUS_SHARING.access(10) { true })
    }
}
