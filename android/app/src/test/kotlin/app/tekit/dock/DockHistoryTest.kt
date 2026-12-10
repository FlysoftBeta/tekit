package app.tekit.dock

import org.junit.Assert.assertEquals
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
}
