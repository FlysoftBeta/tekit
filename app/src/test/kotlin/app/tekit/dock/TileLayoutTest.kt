package app.tekit.dock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.random.Random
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

    private fun assertFilled(grid: TileGrid, cards: List<DockCard>) {
        assertEquals(cards.map { it.key }.toSet(), grid.tiles.map { it.card.key }.toSet())
        assertEquals(cards.size, grid.tiles.size)
        val cells = mutableSetOf<Pair<Int, Int>>()
        for (tile in grid.tiles) {
            for (column in tile.column until tile.column + tile.size.columns) {
                for (row in tile.row until tile.row + tile.size.rows) {
                    assertTrue(column < grid.columns * 2 && row < grid.rows * 2)
                    assertTrue("overlap at $column,$row", cells.add(column to row))
                }
            }
        }
        assertEquals("the grid has a hole", grid.columns * 2 * grid.rows * 2, cells.size)
        assertSeparated(grid, TileSize.WIDE)
    }

    private fun assertSeparated(grid: TileGrid, size: TileSize) {
        val largeTiles = grid.tiles.filter { it.size == size }
        for (left in largeTiles) {
            for (right in largeTiles.filter { it.column == left.column + size.columns }) {
                assertTrue(
                    "${left.card.key} and ${right.card.key} share a side",
                    left.row + size.rows <= right.row || right.row + size.rows <= left.row,
                )
            }
        }
    }

    @Test
    fun `tiles fill the whole grid whatever their number and scores`() {
        val random = Random(1)
        for (count in 1..40) {
            repeat(20) { round ->
                val cards = (1..count).map { index ->
                    val score = if (round == 0) 0.0 else Math.pow(random.nextDouble(), round / 2.0) * 30
                    card("c$index", score, packageName = if (round % 3 == 1) "p${index / 2}" else "c$index")
                }
                for (rows in 1..3) assertFilled(TileLayout.arrange(cards, rows), cards)
            }
        }
    }

    @Test
    fun `cards keep their order from the left`() {
        val cards = (1..6).map { card("c$it") }
        val grid = TileLayout.arrange(cards, 2)
        assertEquals(3, grid.columns)
        assertEquals(cards.map { it.key }, grid.tiles.sortedBy { it.column * 10 + it.row }.map { it.card.key })
    }

    @Test
    fun `frecency decides the size, not the place`() {
        val cards = listOf(card("s1", 0.1), card("m", 4.0), card("s2"), card("w", 10.0), card("s3"), card("s4"))
        val tiles = TileLayout.arrange(cards, 1).tiles.associateBy { it.card.key }
        assertEquals(PlacedTile(cards[0], TileSize.SMALL, 0, 0), tiles["s1"])
        assertEquals(PlacedTile(cards[1], TileSize.MEDIUM, 2, 0), tiles["m"])
        assertEquals(PlacedTile(cards[3], TileSize.WIDE, 4, 0), tiles["w"])
        assertEquals(PlacedTile(cards[5], TileSize.SMALL, 1, 1), tiles["s4"])
    }

    @Test
    fun `small tiles come in fours`() {
        val cards = listOf(card("top", 10.0), card("a", 0.4), card("b", 0.3), card("c", 0.2), card("d", 0.1), card("e"))
        val sizes = TileLayout.arrange(cards, 1).tiles.associate { it.card.key to it.size }
        assertEquals(TileSize.MEDIUM, sizes["a"])
        assertEquals(4, sizes.values.count { it == TileSize.SMALL })
    }

    @Test
    fun `without use data and for several tasks of one app tiles are medium`() {
        assertTrue(TileLayout.arrange(listOf(card("a"), card("b")), 2).tiles.all { it.size == TileSize.MEDIUM })
        val documents = listOf(card("top", 10.0), card("d1", 0.1, "docs"), card("d2", 0.1, "docs"))
        val sizes = TileLayout.arrange(documents, 1).tiles.associate { it.card.key to it.size }
        assertEquals(TileSize.MEDIUM, sizes["d1"])
        assertEquals(TileSize.MEDIUM, sizes["d2"])
    }

    @Test
    fun `compact board uses narrow tall titles and keeps the previous task first`() {
        val previous = card("previous")
        val top = card("top", 10.0)
        val middle = card("medium", 4.0)
        val icon = card("icon", 0.1)
        val board = DockBoard(previous, listOf(top, middle, icon))

        val tiles = TileLayout.arrangeCompact(board, iconRows = 4).tiles
        assertEquals(PlacedTile(previous, TileSize.MEDIUM, 0, 0), tiles.first())
        assertEquals(listOf(TileSize.MEDIUM, TileSize.TALL, TileSize.MEDIUM, TileSize.SMALL), tiles.map { it.size })
        assertEquals(TileSize.MEDIUM, TileLayout.arrangeCompact(board, iconRows = 2).tiles[1].size)
    }

    @Test
    fun `compact board fits mixed tile sizes without overlaps across five rows`() {
        val scores = listOf(10.0, 8.0, 1.0, 0.5, 7.0, 0.2, 6.0, 4.0, 0.0, 3.0, 2.0, 0.4)
        val board = DockBoard(card("previous"), scores.mapIndexed { index, score -> card("c$index", score) })
        for (iconRows in 2..10) {
            val grid = TileLayout.arrangeCompact(board, iconRows)
            assertEquals(board.cards, grid.tiles.map { it.card })
            assertTrue(grid.rows <= (iconRows + 1) / 2)
            assertSeparated(grid, TileSize.TALL)
            val occupied = mutableSetOf<Pair<Int, Int>>()
            for (tile in grid.tiles) {
                for (column in tile.column until tile.column + tile.size.columns) {
                    for (row in tile.row until tile.row + tile.size.rows) {
                        assertTrue(column < grid.columns * 2 && row < iconRows)
                        assertTrue("overlap at $column,$row", occupied.add(column to row))
                    }
                }
            }
        }
    }

    @Test
    fun `compact board keeps tall tiles separated without an empty column`() {
        val first = card("first", 10.0)
        val second = card("second", 9.0)
        val medium = card("medium", 4.0)
        val other = card("other", 3.0)
        val icon = card("icon", 0.1)

        val crowded = TileLayout.arrangeCompact(DockBoard(null, listOf(first, second, medium, other, icon)), iconRows = 4)
        assertEquals(PlacedTile(second, TileSize.MEDIUM, 2, 0), crowded.tiles[1])
        assertSeparated(crowded, TileSize.TALL)

        val spaced = TileLayout.arrangeCompact(DockBoard(null, listOf(first, medium, other, second, icon)), iconRows = 4)
        assertEquals(listOf(0, 4), spaced.tiles.filter { it.size == TileSize.TALL }.map { it.column })
    }

    @Test
    fun `a tall tile leaves the fourth icon row available`() {
        val tall = card("tall", 10.0)
        val icon = card("icon", 0.1)
        val board = DockBoard(null, listOf(tall, icon))
        val grid = TileLayout.arrangeCompact(board, iconRows = 4)

        assertEquals(3 * TileSize.SMALL.rows, TileSize.TALL.rows)
        assertEquals(listOf(PlacedTile(tall, TileSize.TALL, 0, 0), PlacedTile(icon, TileSize.SMALL, 0, 3)), grid.tiles)
        assertEquals(
            listOf(PlacedTile(tall, TileSize.TALL, 0, 0), PlacedTile(icon, TileSize.SMALL, 2, 0)),
            TileLayout.arrangeCompact(board, iconRows = 3).tiles,
        )
    }

    @Test
    fun `compact board stops at the first height that fits the viewport`() {
        val board = DockBoard(card("previous"), (1..5).map { card("c$it") })
        val oneRow = TileLayout.fitCompact(board, iconColumns = 12, maxIconRows = 6)
        val twoRows = TileLayout.fitCompact(board, iconColumns = 6, maxIconRows = 6)

        assertEquals(2, oneRow.usedIconRows)
        assertEquals(4, twoRows.usedIconRows)
        assertEquals(6, twoRows.usedIconColumns)
    }

    @Test
    fun `compact board uses the height limit when it must scroll`() {
        val board = DockBoard(card("previous"), (1..5).map { card("c$it") })
        val overflow = TileLayout.fitCompact(board, iconColumns = 4, maxIconRows = 4)

        assertEquals(TileLayout.arrangeCompact(board, iconRows = 4), overflow)
        assertTrue(overflow.usedIconColumns > 4)
    }

    @Test
    fun `a partial icon group leaves the full blocks together`() {
        val previous = card("previous")
        val top = card("top", 10.0)
        val icon = card("icon", 0.1)
        val medium = card("medium", 4.0)
        val board = DockBoard(previous, listOf(top, icon, medium))
        val grid = TileLayout.arrangeCompact(board, iconRows = 2)

        assertEquals(listOf(0, 2, 6, 4), grid.tiles.map { it.column })
    }

    @Test
    fun `labeled cards stack flush and icons sit underneath them`() {
        val tall = card("tall", 10.0)
        val medium = card("medium", 4.0)
        val first = card("first icon", 0.1)
        val second = card("second icon", 0.2)
        val complete = TileLayout.arrangeCompact(DockBoard(null, listOf(tall, first, medium, second)), iconRows = 6)
        val incomplete = TileLayout.arrangeCompact(DockBoard(null, listOf(tall, first, medium)), iconRows = 6)

        assertEquals(PlacedTile(medium, TileSize.MEDIUM, 0, 3), complete.tiles[2])
        assertEquals(PlacedTile(first, TileSize.SMALL, 0, 5), complete.tiles[1])
        assertEquals(PlacedTile(second, TileSize.SMALL, 1, 5), complete.tiles[3])
        assertEquals(PlacedTile(first, TileSize.SMALL, 0, 5), incomplete.tiles[1])
    }

    /** The visible size mix from the narrow C8 split picker, in reconstructed recency order. */
    private fun narrowPickerSample(): DockBoard = DockBoard(
        card("previous"),
        listOf(
            card("icon1", 0.1), card("tall1", 10.0), card("medium1", 4.0),
            card("medium2", 4.0), card("tall2", 9.0), card("tall3", 8.0),
            card("medium3", 3.0), card("icon2", 0.1), card("medium4", 3.0),
            card("icon3", 0.1), card("icon4", 0.1), card("icon5", 0.1),
        ),
    )

    @Test
    fun `narrow split picker fits all thirteen tiles in eight icon rows without inner holes`() {
        val board = narrowPickerSample()
        val grid = TileLayout.fitCompact(board, iconColumns = 6, maxIconRows = 11)

        assertEquals(board.cards, grid.tiles.map { it.card })
        assertEquals(PlacedTile(board.cards.first(), TileSize.MEDIUM, 0, 0), grid.tiles.first())
        assertEquals(6, grid.usedIconColumns)
        assertEquals(8, grid.usedIconRows)
        assertEquals(3, grid.tiles.count { it.size == TileSize.TALL })
        assertSeparated(grid, TileSize.TALL)
        for (column in 0 until grid.usedIconColumns) {
            val occupied = grid.tiles
                .filter { column in it.column until it.column + it.size.columns }
                .flatMap { it.row until it.row + it.size.rows }
                .sorted()
            assertEquals((0 until occupied.size).toList(), occupied)
        }
    }

    @Test
    fun `bottom-up picker aligns every occupied column on the same bottom row`() {
        val board = narrowPickerSample()
        val original = TileLayout.fitCompact(board, iconColumns = 6, maxIconRows = 11)
        val grid = original.fromBottom()

        assertEquals(original.usedIconRows, grid.usedIconRows)
        assertEquals(original.usedIconColumns, grid.usedIconColumns)
        assertEquals(board.cards, grid.tiles.map { it.card })
        assertEquals(grid.usedIconRows, grid.tiles.first().row + grid.tiles.first().size.rows)
        for (column in 0 until grid.usedIconColumns) {
            val occupied = grid.tiles
                .filter { column in it.column until it.column + it.size.columns }
                .flatMap { it.row until it.row + it.size.rows }
                .sorted()
            assertEquals((grid.usedIconRows - occupied.size until grid.usedIconRows).toList(), occupied)
        }
        assertSeparated(grid, TileSize.TALL)
    }

    @Test
    fun `scrolling layout keeps labeled recency order when it fits as well`() {
        val board = narrowPickerSample()
        val grid = TileLayout.fitCompact(board, iconColumns = 6, maxIconRows = 6)
        val labeled = grid.tiles.filter { it.size != TileSize.SMALL }

        assertEquals(8, grid.usedIconColumns)
        assertEquals(6, grid.usedIconRows)
        assertEquals(labeled, labeled.sortedWith(compareBy(PlacedTile::column, PlacedTile::row)))
    }

    @Test
    fun `wide tiles have a smaller tile between them and after a wide previous card`() {
        val cards = listOf(card("first", 10.0), card("second", 9.0), card("m", 4.0), card("n", 3.0), card("o", 2.0))
        val grid = TileLayout.arrange(cards, 1, hasPrevious = true)

        assertFilled(grid, cards)
        assertEquals(TileSize.MEDIUM, grid.tiles.first().size)
        assertEquals(2, grid.tiles.count { it.size == TileSize.WIDE })
    }
}
