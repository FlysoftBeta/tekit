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
    fun theMainCompanionAttachOwnsOnlyTheDisplayBaseline() {
        assertEquals(setOf(BootStep.DISPLAY_BASELINE), bootSteps(CallerRole.COMPANION))
    }
}
