package app.tekit.companion.activation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineerModeForegroundTest {
    @Test
    fun `only the vendor package keeps the activation overlay`() {
        assertTrue(engineeringModeInForeground("com.sprd.engineermode"))
        assertFalse(engineeringModeInForeground("com.android.launcher3"))
        assertFalse(engineeringModeInForeground("app.tekit"))
    }

    @Test
    fun `an unreadable active window counts as left`() {
        assertFalse(engineeringModeInForeground(null))
    }
}
