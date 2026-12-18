package app.tekit.daemon.companion

import app.tekit.daemon.requireActivityComponent
import app.tekit.daemon.startActivityArguments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DockHandlersTest {
    @Test
    fun targetIsTheFixedManagedDockActivity() {
        assertEquals("app.tekit/app.tekit.DockActivity", DockOpenRules.COMPONENT)
        assertEquals(DockOpenRules.COMPONENT, requireActivityComponent(DockOpenRules.COMPONENT))
    }

    @Test
    fun launchArgumentsStartOnlyTheFixedDockInTheTargetUser() {
        assertEquals(
            listOf(
                "/system/bin/am",
                "start",
                "-W",
                "-n",
                "app.tekit/app.tekit.DockActivity",
                "--user",
                "10",
            ),
            startActivityArguments(DockOpenRules.COMPONENT, 10),
        )
    }

    @Test
    fun targetUserMustBeAManagedProfileUser() {
        assertEquals(10, DockOpenRules.targetUser(10, setOf(10, 11)))
        assertNull("main user", DockOpenRules.targetUser(0, setOf(0)))
        assertNull("not managed", DockOpenRules.targetUser(11, setOf(10)))
        assertNull("negative", DockOpenRules.targetUser(-1, setOf(-1)))
        assertNull("out of range", DockOpenRules.targetUser(100_000, setOf(100_000)))
    }

    @Test
    fun onlyAnAttachedCompanionSessionMayOpenTheDock() {
        assertTrue(DockOpenRules.allowsSession(companionAttached = true))
        assertFalse(DockOpenRules.allowsSession(companionAttached = false))
    }
}
