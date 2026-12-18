package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherEntryPolicyTest {
    @Test
    fun `primary opens the settings page`() {
        assertEquals(
            LauncherEntryAction.OPEN_SETTINGS,
            LauncherEntryPolicy.action(RuntimeRole.PRIMARY),
        )
    }

    @Test
    fun `companion opens the dock trampoline`() {
        assertEquals(
            LauncherEntryAction.OPEN_DOCK,
            LauncherEntryPolicy.action(RuntimeRole.COMPANION),
        )
    }

    @Test
    fun `unsupported and unknown roles finish`() {
        assertEquals(
            LauncherEntryAction.FINISH,
            LauncherEntryPolicy.action(RuntimeRole.UNSUPPORTED),
        )
        assertEquals(LauncherEntryAction.FINISH, LauncherEntryPolicy.action(null))
    }
}
