package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TileLayoutTest {
    private fun card(name: String, score: Double = 0.0, packageName: String = name) = DockCard(
        key = name,
        packageName = packageName,
        component = null,
        title = name,
        subtitle = null,
        lastActiveAt = 0,
        score = score,
        state = DockCardState.Recent,
    )

    private val recent = listOf(card("r1"), card("r2"), card("r3"))

    private fun List<PlacedTile>.of(key: String) = single { it.card.key == key }

    @Test
    fun `recent tasks fill the bottom left whatever the others are`() {
        for (others in listOf(emptyList(), (1..30).map { card("o$it", 31.0 - it) })) {
            for (rows in 1..3) {
                val tiles = TileLayout.arrange(DockBoard(recent, others), rows)
                recent.forEachIndexed { index, card ->
                    assertEquals(PlacedTile(card, TileSize.MEDIUM, index * 2, rows * 2 - 2), tiles.of(card.key))
                }
            }
        }
    }

    @Test
    fun `tiles never overlap and stay inside the rows`() {
        val others = (1..30).map { card("o$it", 1000.0 / (it * it)) } +
            listOf(card("d1", 0.5, "docs"), card("d2", 0.5, "docs"))
        for (rows in 1..3) {
            val cells = mutableSetOf<Pair<Int, Int>>()
            for (tile in TileLayout.arrange(DockBoard(recent, others), rows)) {
                assertTrue(tile.row + tile.size.rows <= rows * 2)
                for (column in tile.column until tile.column + tile.size.columns) {
                    for (row in tile.row until tile.row + tile.size.rows) assertTrue(cells.add(column to row))
                }
            }
        }
    }

    @Test
    fun `frecency decides the size`() {
        val others = listOf(card("a", 10.0), card("b", 4.0), card("c", 1.0), card("d", 0.0))
        val tiles = TileLayout.arrange(DockBoard(recent, others), 2)
        assertEquals(PlacedTile(others[0], TileSize.WIDE, 0, 0), tiles.of("a"))
        assertEquals(PlacedTile(others[1], TileSize.MEDIUM, 4, 0), tiles.of("b"))
        assertEquals(PlacedTile(others[2], TileSize.SMALL, 6, 0), tiles.of("c"))
        assertEquals(PlacedTile(others[3], TileSize.SMALL, 7, 0), tiles.of("d"))
    }

    @Test
    fun `without use data and for several tasks of one app tiles are medium`() {
        val unused = TileLayout.arrange(DockBoard(emptyList(), listOf(card("a"), card("b"))), 2)
        assertTrue(unused.all { it.size == TileSize.MEDIUM })
        val documents = listOf(card("top", 10.0), card("d1", 0.1, "docs"), card("d2", 0.1, "docs"))
        val tiles = TileLayout.arrange(DockBoard(emptyList(), documents), 2)
        assertEquals(TileSize.MEDIUM, tiles.of("d1").size)
        assertEquals(TileSize.MEDIUM, tiles.of("d2").size)
    }
}
