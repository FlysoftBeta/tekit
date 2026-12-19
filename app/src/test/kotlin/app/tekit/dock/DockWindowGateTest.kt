package app.tekit.dock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockWindowGateTest {
    @Test
    fun `a window that was never resumed starts a new board`() {
        assertTrue(DockWindowGate().resetOnNewIntent())
    }

    @Test
    fun `a resumed dock ignores the next assist`() {
        val gate = DockWindowGate()
        gate.onResumed()
        assertFalse(gate.resetOnNewIntent())
        assertFalse(gate.resetOnNewIntent())
    }

    @Test
    fun `a paused dock resets on the next assist`() {
        val gate = DockWindowGate()
        gate.onResumed()
        gate.onPaused()
        assertTrue(gate.resetOnNewIntent())
    }

    @Test
    fun `resuming again makes the dock ignore assists`() {
        val gate = DockWindowGate()
        gate.onResumed()
        gate.onPaused()
        gate.onResumed()
        assertFalse(gate.resetOnNewIntent())
    }
}
