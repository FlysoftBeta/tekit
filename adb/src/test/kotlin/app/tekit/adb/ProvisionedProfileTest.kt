package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisionedProfileTest {
    @Test
    fun acceptsTheSoleCandidateWithAnAbsentOrMatchingMarker() {
        assertEquals(10, selectProvisionedUser(listOf(10), null, null))
        assertEquals(10, selectProvisionedUser(listOf(10), "10", 10))
        verifyProvisionedOwner(10, "app.tekit/app.tekit.primary.PrimaryAdminReceiver")
    }

    @Test
    fun refusesMissingAmbiguousAndConflictingTargets() {
        assertRefusesDeployment { selectProvisionedUser(emptyList(), null, null) }
        assertRefusesDeployment { selectProvisionedUser(listOf(10, 11), "10", null) }
        assertRefusesDeployment { selectProvisionedUser(listOf(10), "11", null) }
        assertRefusesDeployment { selectProvisionedUser(listOf(10), "invalid", null) }
        assertRefusesDeployment { selectProvisionedUser(listOf(0), null, null) }
        assertRefusesDeployment { selectProvisionedUser(listOf(11), null, 10) }
    }

    @Test
    fun requiresTheExactAdminComponentAsProfileOwner() {
        assertRefusesDeployment { verifyProvisionedOwner(10, null) }
        assertRefusesDeployment { verifyProvisionedOwner(10, "other.dpc/other.dpc.AdminReceiver") }
        assertRefusesDeployment { verifyProvisionedOwner(10, "app.tekit/app.tekit.OtherAdmin") }
    }

    private fun assertRefusesDeployment(block: () -> Unit) {
        val failure = assertThrows(BootstrapFailure::class.java) { block() }
        assertTrue(failure.message.orEmpty().contains("authorized administrator"))
    }
}
