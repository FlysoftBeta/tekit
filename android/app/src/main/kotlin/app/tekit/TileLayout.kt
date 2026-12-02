package app.tekit

/** Tile sizes in half blocks. */
internal enum class TileSize(val columns: Int, val rows: Int) {
    SMALL(1, 1),
    MEDIUM(2, 2),
    WIDE(4, 2),
}

/** A tile and its top left corner in half blocks. */
internal data class PlacedTile(val card: DockCard, val size: TileSize, val column: Int, val row: Int)

/**
 * Packs the dock's tiles into rows of blocks. A block holds one medium tile or four small ones, a
 * wide tile takes two blocks side by side, so tiles always line up. The most recent tasks fill the
 * left end of the bottom row; the others flow around them, biggest and most used first.
 */
internal object TileLayout {
    fun arrange(board: DockBoard, blockRows: Int): List<PlacedTile> {
        val taken = mutableSetOf<Pair<Int, Int>>()
        fun place(columns: Int): Pair<Int, Int> {
            var column = 0
            while (true) {
                for (row in 0 until blockRows) {
                    val blocks = (column until column + columns).map { it to row }
                    if (blocks.none { it in taken }) {
                        taken += blocks
                        return column to row
                    }
                }
                column++
            }
        }

        val placed = board.recent.mapIndexed { column, card ->
            taken += column to blockRows - 1
            PlacedTile(card, TileSize.MEDIUM, column * 2, (blockRows - 1) * 2)
        }.toMutableList()
        val sized = sizes(board.others)
        for ((card, size) in sized.filter { it.second != TileSize.SMALL }) {
            val (column, row) = place(size.columns / 2)
            placed += PlacedTile(card, size, column * 2, row * 2)
        }
        for (group in sized.filter { it.second == TileSize.SMALL }.chunked(SMALL_PER_BLOCK)) {
            val (column, row) = place(1)
            group.forEachIndexed { index, (card, size) ->
                placed += PlacedTile(card, size, column * 2 + index % 2, row * 2 + index / 2)
            }
        }
        return placed
    }

    /**
     * Sizes relative to the most used package. Cards of a package that has several stay readable:
     * only their titles tell them apart.
     */
    private fun sizes(cards: List<DockCard>): List<Pair<DockCard, TileSize>> {
        val top = cards.maxOfOrNull { it.score } ?: 0.0
        val perPackage = cards.groupingBy { it.packageName }.eachCount()
        var wide = 0
        return cards.map { card ->
            val share = if (top > 0) card.score / top else 0.0
            card to when {
                perPackage.getValue(card.packageName) > 1 -> TileSize.MEDIUM
                share >= WIDE_SHARE && wide < MAX_WIDE -> TileSize.WIDE.also { wide++ }
                share >= MEDIUM_SHARE || top <= 0 -> TileSize.MEDIUM
                else -> TileSize.SMALL
            }
        }
    }

    private const val SMALL_PER_BLOCK = 4
    private const val MAX_WIDE = 2
    private const val WIDE_SHARE = 0.6
    private const val MEDIUM_SHARE = 0.25
}
