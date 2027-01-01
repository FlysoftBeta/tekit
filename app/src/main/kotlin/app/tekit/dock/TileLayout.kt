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
        for (iconRows in TileSize.MEDIUM.rows until maxIconRows) {
            val layout = arrangeCompact(board, iconRows)
            if (layout.usedIconColumns <= iconColumns) return layout
        }
        return arrangeCompact(board, maxIconRows)
    }

    /** Packs compact tiles from the leading column, keeping the previous task first. */
    fun arrangeCompact(board: DockBoard, iconRows: Int): TileGrid {
        require(iconRows >= TileSize.MEDIUM.rows)
        val bySize = rankedSizes(board.others)
        val occupied = mutableSetOf<Pair<Int, Int>>()
        val tiles = mutableListOf<PlacedTile>()
        val icons = ArrayDeque<DockCard>()
        var width = 0
        var height = 0

        fun findSpace(size: TileSize): Pair<Int, Int>? {
            // Labelled tiles start on a full-block boundary.
            return (0..(width + 1) step 2).firstNotNullOfOrNull { column ->
                (0..(iconRows - size.rows) step 2).firstOrNull { row ->
                    !tiles.hasAdjacentTile(size, column, row) && cells(size, column, row).none(occupied::contains)
                }?.let { row -> column to row }
            }
        }

        fun place(card: DockCard, size: TileSize, column: Int, row: Int) {
            occupied.addAll(cells(size, column, row))
            width = maxOf(width, column + size.columns)
            height = maxOf(height, row + size.rows)
            tiles += PlacedTile(card, size, column, row)
        }

        for (card in board.cards) {
            val preferred = when (bySize[card.key]) {
                TileSize.WIDE -> if (iconRows >= TileSize.TALL.rows) TileSize.TALL else TileSize.MEDIUM
                TileSize.SMALL -> TileSize.SMALL
                else -> TileSize.MEDIUM
            }
            if (preferred == TileSize.SMALL) {
                icons.addLast(card)
                continue
            }
            val position = findSpace(preferred)
            val size = if (position == null) TileSize.MEDIUM else preferred
            val (column, row) = position ?: checkNotNull(findSpace(size))
            place(card, size, column, row)
        }

        if (icons.isNotEmpty()) {
            val gaps = buildList {
                for (column in 0 until width step 2) {
                    for (row in 0 until height step 2) {
                        val empty = cells(TileSize.MEDIUM, column, row).filter { (x, y) ->
                            x < width && y < height && (x to y) !in occupied
                        }
                        if (empty.isNotEmpty()) add(empty)
                    }
                }
            }
            for (gap in gaps.sortedBy { it.size }) {
                if (gap.size > icons.size) break
                for ((column, row) in gap) place(icons.removeFirst(), TileSize.SMALL, column, row)
            }

            // Partial groups belong on the bottom or trailing edge.
            val boardWidth = width
            edge@ for (row in height until iconRows) {
                for (column in 0 until boardWidth) {
                    if (icons.isEmpty()) break@edge
                    place(icons.removeFirst(), TileSize.SMALL, column, row)
                }
            }
            while (icons.isNotEmpty()) {
                val column = width
                for (row in 0 until minOf(iconRows, icons.size)) {
                    place(icons.removeFirst(), TileSize.SMALL, column, row)
                }
            }
        }
        val byCard = tiles.associateBy { it.card.key }
        return TileGrid(maxOf(1, (height + 1) / 2), (width + 1) / 2, board.cards.map { byCard.getValue(it.key) })
    }

    private fun List<PlacedTile>.hasAdjacentTile(size: TileSize, column: Int, row: Int): Boolean {
        if (size != TileSize.TALL && size != TileSize.WIDE) return false
        return any { other ->
            other.size == size &&
                (other.column + size.columns == column || column + size.columns == other.column) &&
                other.row < row + size.rows && row < other.row + size.rows
        }
    }

    private fun cells(size: TileSize, column: Int, row: Int) =
        (column until column + size.columns).flatMap { x -> (row until row + size.rows).map { y -> x to y } }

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
