package app.tekit.daemon.mdm

import app.tekit.daemon.CallerRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BootCoordinatorTest {
    @Test
    fun theManagedPrimaryAttachTriggersNoMainScopeBootStep() {
        assertTrue(bootSteps(CallerRole.PRIMARY).isEmpty())
    }

    @Test
    fun theMainCompanionAttachOwnsSelfRegistrationAndTheDisplayBaseline() {
        assertEquals(
            setOf(BootStep.SELF_REGISTRATION, BootStep.DISPLAY_BASELINE),
            bootSteps(CallerRole.COMPANION),
        )
    }
}
