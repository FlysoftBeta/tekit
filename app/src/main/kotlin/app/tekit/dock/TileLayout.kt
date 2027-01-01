package app.tekit.dock

import kotlin.math.abs

/** Tile sizes in half blocks. */
internal enum class TileSize(val columns: Int, val rows: Int) {
    SMALL(1, 1),
    MEDIUM(2, 2),
    WIDE(4, 2),
    TALL(2, 3),
}

/** A tile and its top left corner in half blocks. */
internal data class PlacedTile(val card: DockCard, val size: TileSize, val column: Int, val row: Int)

/** Tiles in a grid of [rows] by [columns] blocks. */
internal data class TileGrid(val rows: Int, val columns: Int, val tiles: List<PlacedTile>) {
    val usedIconColumns: Int get() = tiles.maxOfOrNull { it.column + it.size.columns } ?: 0
    val usedIconRows: Int get() = tiles.maxOfOrNull { it.row + it.size.rows } ?: 0

    fun fromBottom(): TileGrid {
        val height = usedIconRows
        return copy(tiles = tiles.map { it.copy(row = height - it.row - it.size.rows) })
    }
}

/**
 * Packs tiles into a full rectangle of blocks. A block holds one medium tile or four small ones, a
 * wide tile takes two blocks side by side. Cards keep their order from the left, so the order is
 * time; frecency decides the size. Where the sizes do not add up to a rectangle, the tiles closest
 * to the wide threshold are widened or narrowed.
 */
internal object TileLayout {
    fun arrange(cards: List<DockCard>, rows: Int, hasPrevious: Boolean = false): TileGrid {
        if (cards.isEmpty()) return TileGrid(1, 0, emptyList())
        return pack(pieces(cards), rows, hasPrevious)
            // Medium tiles alone always make a rectangle once one or two of them are widened.
            ?: pack(cards.map { Piece(listOf(it), TileSize.MEDIUM, 0.0) }, rows, hasPrevious)
            ?: error("${cards.size} medium tiles do not fill $rows rows")
    }

    /** Uses the shortest board that fits. An overflowing board uses the full height budget. */
    fun fitCompact(board: DockBoard, iconColumns: Int, maxIconRows: Int): TileGrid {
        val order = compareBy<TileGrid> { (it.usedIconColumns - iconColumns).coerceAtLeast(0) }
            .thenBy { it.usedIconRows }
            .thenByDescending { grid -> grid.tiles.count { it.size == TileSize.TALL } }
        for (iconRows in TileSize.MEDIUM.rows..maxIconRows) {
            // The chronological candidate wins when it fits as well and retains the same sizes.
            val recentFirst = arrangeCompact(board, iconRows, keepOrder = true)
            val dense = arrangeCompact(board, iconRows)
            val layout = minOf(recentFirst, dense, order)
            if (layout.usedIconColumns <= iconColumns || iconRows == maxIconRows) return layout
        }
        error("A compact board needs room for a medium tile")
    }

    /** Stacks labelled tiles and places icons along the exposed edges of those columns. */
    fun arrangeCompact(board: DockBoard, iconRows: Int, keepOrder: Boolean = false): TileGrid {
        require(iconRows >= TileSize.MEDIUM.rows)
        val cards = board.cards
        val bySize = rankedSizes(board.others)
        val tiles = mutableListOf<PlacedTile>()
        val icons = ArrayDeque<DockCard>()
        val heights = mutableListOf<Int>()

        fun findColumn(size: TileSize): Int? {
            val start = if (keepOrder) heights.lastIndex.coerceAtLeast(0) else 0
            return (start..heights.size).firstOrNull { column ->
                val row = heights.getOrElse(column) { 0 }
                row + size.rows <= iconRows &&
                    !tiles.hasAdjacentTile(size, column * TileSize.MEDIUM.columns, row)
            }
        }

        for (card in cards) {
            val preferred = when (bySize[card.key]) {
                TileSize.WIDE -> if (iconRows >= TileSize.TALL.rows) TileSize.TALL else TileSize.MEDIUM
                TileSize.SMALL -> TileSize.SMALL
                else -> TileSize.MEDIUM
            }
            if (preferred == TileSize.SMALL) {
                icons.addLast(card)
                continue
            }
            val availableColumn = findColumn(preferred)
            val size = if (availableColumn == null) TileSize.MEDIUM else preferred
            val column = availableColumn ?: checkNotNull(findColumn(size))
            if (column == heights.size) heights.add(0)
            tiles += PlacedTile(card, size, column * TileSize.MEDIUM.columns, heights[column])
            heights[column] += size.rows
        }

        val iconHeights = heights.flatMap { listOf(it, it) }.toMutableList()
        for (icon in icons) {
            val column = iconHeights.indices.minByOrNull { iconHeights[it] }
                ?.takeIf { iconHeights[it] < iconRows } ?: iconHeights.size
            if (column == iconHeights.size) iconHeights.add(0)
            tiles += PlacedTile(icon, TileSize.SMALL, column, iconHeights[column])
            iconHeights[column]++
        }
        val byCard = tiles.associateBy { it.card.key }
        val height = iconHeights.maxOrNull() ?: 0
        return TileGrid(maxOf(1, (height + 1) / 2), (iconHeights.size + 1) / 2, cards.map { byCard.getValue(it.key) })
    }

    private fun List<PlacedTile>.hasAdjacentTile(size: TileSize, column: Int, row: Int): Boolean {
        if (size != TileSize.TALL && size != TileSize.WIDE) return false
        return any { other ->
            other.size == size &&
                (other.column + size.columns == column || column + size.columns == other.column) &&
                other.row < row + size.rows && row < other.row + size.rows
        }
    }

    /** Something that takes whole blocks: one medium or wide tile, or four small ones. */
    private data class Piece(val cards: List<DockCard>, val size: TileSize, val share: Double) {
        val blocks: Int get() = if (size == TileSize.WIDE) 2 else 1

        fun resized() = copy(size = if (size == TileSize.WIDE) TileSize.MEDIUM else TileSize.WIDE)
    }

    private fun pieces(cards: List<DockCard>): List<Piece> {
        val sizes = rankedSizes(cards)
        val smallTiles = cards.filter { sizes[it.key] == TileSize.SMALL }.sortedByDescending { it.score }
        for (card in smallTiles.take(smallTiles.size % SMALL_PER_BLOCK)) sizes[card.key] = TileSize.MEDIUM
        val top = cards.maxOf { it.score }
        val pieces = mutableListOf<Piece>()
        val small = mutableListOf<DockCard>()
        var smallAt = 0
        for (card in cards) {
            val size = sizes.getValue(card.key)
            if (size != TileSize.SMALL) {
                pieces += Piece(listOf(card), size, if (top > 0) card.score / top else 0.0)
                continue
            }
            if (small.isEmpty()) smallAt = pieces.size
            small += card
            if (small.size == SMALL_PER_BLOCK) {
                pieces.add(smallAt, Piece(small.toList(), TileSize.SMALL, 0.0))
                small.clear()
            }
        }
        return pieces
    }

    /** Sizes relative to the most used package. Multiple tasks of one app keep their titles. */
    private fun rankedSizes(cards: List<DockCard>): MutableMap<String, TileSize> {
        val top = cards.maxOfOrNull { it.score } ?: return mutableMapOf()
        val perPackage = cards.groupingBy { it.packageName }.eachCount()
        val wideLimit = 1 + cards.size / CARDS_PER_WIDE
        val sizes = mutableMapOf<String, TileSize>()
        var wide = 0
        val byScore = cards.sortedByDescending { it.score }
        for (card in byScore) {
            val share = if (top > 0) card.score / top else 0.0
            sizes[card.key] = when {
                top <= 0 || perPackage.getValue(card.packageName) > 1 -> TileSize.MEDIUM
                share >= WIDE_SHARE && wide < wideLimit -> TileSize.WIDE.also { wide++ }
                share >= MEDIUM_SHARE -> TileSize.MEDIUM
                else -> TileSize.SMALL
            }
        }
        return sizes
    }

    /** Null when no two resized pieces make a rectangle. */
    private fun pack(pieces: List<Piece>, rows: Int, hasPrevious: Boolean): TileGrid? {
        val usedRows = minOf(rows, pieces.size)
        val resizable = pieces.indices
            .filter { pieces[it].size != TileSize.SMALL }
            .sortedBy { abs(pieces[it].share - WIDE_SHARE) }
        val changes = sequence {
            yield(emptySet())
            for (index in resizable) yield(setOf(index))
            for (second in resizable.indices) {
                for (first in 0 until second) yield(setOf(resizable[first], resizable[second]))
            }
        }
        return changes
            .map { change -> pieces.mapIndexed { index, piece -> if (index in change) piece.resized() else piece } }
            .firstNotNullOfOrNull { place(it, usedRows, hasPrevious) }
    }

    /** Fills the grid column by column; in the last column only one-block pieces still fit. */
    private fun place(pieces: List<Piece>, rows: Int, hasPrevious: Boolean): TileGrid? {
        val blocks = pieces.sumOf { it.blocks }
        if (blocks % rows != 0) return null
        val columns = blocks / rows
        val remaining = pieces.toMutableList()
        val taken = mutableSetOf<Pair<Int, Int>>()
        val tiles = mutableListOf<PlacedTile>()
        for (column in 0 until columns) {
            for (row in 0 until rows) {
                if (column to row in taken) continue
                val besidePrevious = hasPrevious && rows == 1 && column == 0
                val index = remaining.indexOfFirst {
                    column + it.blocks <= columns && !(besidePrevious && it.size == TileSize.WIDE) &&
                        !tiles.hasAdjacentTile(it.size, column * 2, row * 2)
                }
                if (index < 0) return null
                val piece = remaining.removeAt(index)
                if (piece.blocks == 2) taken += column + 1 to row
                piece.cards.forEachIndexed { position, card ->
                    tiles += PlacedTile(card, piece.size, column * 2 + position % 2, row * 2 + position / 2)
                }
            }
        }
        return TileGrid(rows, columns, tiles)
    }

    private const val SMALL_PER_BLOCK = 4
    private const val CARDS_PER_WIDE = 5
    private const val WIDE_SHARE = 0.5
    private const val MEDIUM_SHARE = 0.15
}
