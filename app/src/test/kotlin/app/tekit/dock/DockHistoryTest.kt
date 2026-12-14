package app.tekit.dock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DockHistoryTest {
    @Test
    fun `a pin order moves only the apps it names`() {
        val history = DockHistory(pinned = listOf("a", "hidden", "b", "c"))
        assertEquals(
            listOf("c", "hidden", "a", "b"),
            history.withPinnedOrder(listOf("c", "a", "b")).pinned,
        )
    }

    @Test
    fun `an order without pinned apps keeps their places`() {
        val history = DockHistory(pinned = listOf("a", "b"))
        assertEquals(history.pinned, history.withPinnedOrder(emptyList()).pinned)
        assertEquals(history.pinned, history.withPinnedOrder(listOf("missing")).pinned)
    }

    @Test
    fun `the history is written in the current version shape`() {
        assertEquals(
            """{"version":2,"usageUntil":null,"foreground":null,"packages":[],"pinned":["app.tekit"]}""" + "\n",
            DockHistoryCodec.encode(DockHistory()),
        )
    }

    @Test
    fun `an encoded history decodes back to itself`() {
        val history = DockHistory(
            usageUntil = 5,
            foreground = "com.a",
            packages = listOf(PackageUse("com.a", 1.5, 4, 4, fromDrawer = true)),
            pinned = listOf("com.a", "app.tekit"),
        )
        assertEquals(StoredDockHistory.Current(history), DockHistoryCodec.decode(DockHistoryCodec.encode(history)))
    }

    @Test
    fun `a missing pinned list keeps the console pin`() {
        val text =
            """{"version":2,"usageUntil":null,"foreground":null,"packages":[]}"""

        assertEquals(
            StoredDockHistory.Current(DockHistory()),
            DockHistoryCodec.decode(text),
        )
    }

    @Test
    fun `an unknown field makes the history unreadable`() {
        val text = """{"version":2,"usageUntil":null,"foreground":null,"packages":[],"pinned":[],"extra":1}"""
        assertThrows(CorruptDockHistory::class.java) { DockHistoryCodec.decode(text) }
    }

    @Test
    fun `a version 1 record decodes into the current version`() {
        val text = """{"version":1,"usageUntil":null,"foreground":null,"packages":[]}"""

        assertEquals(StoredDockHistory.Current(DockHistory()), DockHistoryCodec.decode(text))
    }
}
