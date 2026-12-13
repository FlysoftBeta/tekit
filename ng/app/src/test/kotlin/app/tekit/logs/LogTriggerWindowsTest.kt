package app.tekit.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogTriggerWindowsTest {
    private val keyword = LogTriggerKey(LogReason.KEYWORD, "fatal exception")

    @Test
    fun `a repeated trigger inside the window is coalesced`() {
        val windows = LogTriggerWindows()

        assertTrue(windows.register(keyword, "item-1"))
        assertFalse(windows.register(keyword, "item-2"))

        assertEquals(1, windows.size)
        assertTrue(windows.isOpen(keyword))
    }

    @Test
    fun `a different trigger or reason opens its own window`() {
        val windows = LogTriggerWindows()
        windows.register(keyword, "item-1")

        assertTrue(windows.register(LogTriggerKey(LogReason.KEYWORD, "anr in"), "item-2"))
        assertTrue(windows.register(LogTriggerKey(LogReason.PRESET, "CRASH"), "item-3"))
        assertTrue(windows.register(LogTriggerKey(LogReason.BOOT, null), "item-4"))

        assertEquals(4, windows.size)
    }

    @Test
    fun `closing an item lets the same trigger open a new one`() {
        val windows = LogTriggerWindows()
        windows.register(keyword, "item-1")

        windows.close("item-1")

        assertFalse(windows.isOpen(keyword))
        assertTrue(windows.register(keyword, "item-2"))
    }

    @Test
    fun `closing an unknown item changes nothing`() {
        val windows = LogTriggerWindows()
        windows.register(keyword, "item-1")

        windows.close("item-2")

        assertTrue(windows.isOpen(keyword))
        assertEquals(1, windows.size)
    }

    @Test
    fun `clear drops every window`() {
        val windows = LogTriggerWindows()
        windows.register(keyword, "item-1")
        windows.register(LogTriggerKey(LogReason.PRESET, "CRASH"), "item-2")

        windows.clear()

        assertEquals(0, windows.size)
        assertTrue(windows.register(keyword, "item-3"))
    }
}
