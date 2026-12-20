package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileVpnPolicyTest {
    private val ownPackage = "app.tekit"

    @Test
    fun `an existing VPN configuration does not replace a policy owner`() {
        assertEquals(
            ProfileVpnReadiness.NEEDS_ADMIN,
            vpnReadiness(ownPackage, ownPackage, lockdown = true, authorized = true, owner = false),
        )
        assertEquals(
            ProfileVpnReadiness.READY,
            vpnReadiness(ownPackage, ownPackage, lockdown = true, authorized = true, owner = true),
        )
    }

    @Test
    fun `lockdown and VPN authorization are checked independently`() {
        assertEquals(
            ProfileVpnReadiness.NEEDS_ADMIN,
            vpnReadiness(ownPackage, ownPackage, lockdown = false, authorized = true, owner = false),
        )
        assertEquals(
            ProfileVpnReadiness.NEEDS_CONFIGURATION,
            vpnReadiness(ownPackage, null, lockdown = false, authorized = false, owner = true),
        )
        assertEquals(
            ProfileVpnReadiness.NEEDS_AUTHORIZATION,
            vpnReadiness(ownPackage, ownPackage, lockdown = true, authorized = false, owner = true),
        )
    }

    @Test
    fun `disabled intent distinguishes cleared policy from missing management rights`() {
        assertEquals(
            ProfileVpnReadiness.INACTIVE,
            vpnReadiness(ownPackage, null, lockdown = false, authorized = false, owner = true, wanted = false),
        )
        assertEquals(
            ProfileVpnReadiness.NEEDS_ADMIN_TO_DISABLE,
            vpnReadiness(ownPackage, ownPackage, lockdown = true, authorized = true, owner = false, wanted = false),
        )
    }

    @Test
    fun `another always-on package prevents changing the current VPN policy`() {
        val otherPackage = "example.vpn"
        assertFalse(canChangeVpnPackage(ownPackage, otherPackage))
        assertEquals(
            ProfileVpnReadiness.OTHER_PACKAGE,
            vpnReadiness(ownPackage, otherPackage, lockdown = true, authorized = false, owner = true),
        )
    }

    @Test
    fun `losing the connection during the policy read skips the write`() {
        var connected = true
        var wrote = false

        val applied = writeVpnPolicyIfCurrent(
            verifySelection = {
                assertTrue(connected)
                connected = false
            },
            stillCurrent = { connected },
        ) { wrote = true }

        assertFalse(applied)
        assertFalse(wrote)
    }

    @Test
    fun `a live connection permits the policy write after selection is verified`() {
        var verified = false
        var writes = 0

        val applied = writeVpnPolicyIfCurrent(
            verifySelection = { verified = true },
            stillCurrent = { true },
        ) {
            assertTrue(verified)
            writes++
        }

        assertTrue(applied)
        assertEquals(1, writes)
    }
}
