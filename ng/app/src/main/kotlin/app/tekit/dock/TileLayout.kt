package app.tekit.dock

import kotlin.math.abs

/** Tile sizes in half blocks. */
internal enum class TileSize(val columns: Int, val rows: Int) {
    SMALL(1, 1),
    MEDIUM(2, 2),
    WIDE(4, 2),
}

/** A tile and its top left corner in half blocks. */
internal data class PlacedTile(val card: DockCard, val size: TileSize, val column: Int, val row: Int)

/** Tiles that fill a grid of [rows] by [columns] blocks without a hole. */
internal data class TileGrid(val rows: Int, val columns: Int, val tiles: List<PlacedTile>)

/**
 * Packs tiles into a full rectangle of blocks. A block holds one medium tile or four small ones, a
 * wide tile takes two blocks side by side. Cards keep their order from the left, so the order is
 * time; frecency decides the size. Where the sizes do not add up to a rectangle, the tiles closest
 * to the wide threshold are widened or narrowed.
 */
internal object TileLayout {
    fun arrange(cards: List<DockCard>, rows: Int): TileGrid {
        if (cards.isEmpty()) return TileGrid(1, 0, emptyList())
        return pack(pieces(cards), rows)
            // Medium tiles alone always make a rectangle once one or two of them are widened.
            ?: pack(cards.map { Piece(listOf(it), TileSize.MEDIUM, 0.0) }, rows)
            ?: error("${cards.size} medium tiles do not fill $rows rows")
    }

    /** Something that takes whole blocks: one medium or wide tile, or four small ones. */
    private data class Piece(val cards: List<DockCard>, val size: TileSize, val share: Double) {
        val blocks: Int get() = if (size == TileSize.WIDE) 2 else 1

        fun resized() = copy(size = if (size == TileSize.WIDE) TileSize.MEDIUM else TileSize.WIDE)
    }

    private fun pieces(cards: List<DockCard>): List<Piece> {
        val sizes = sizes(cards)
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

    /**
     * Sizes relative to the most used package. Cards of a package that has several stay readable:
     * only their titles tell them apart. Small tiles come in fours; the most used of the odd ones
     * are medium.
     */
    private fun sizes(cards: List<DockCard>): Map<String, TileSize> {
        val top = cards.maxOf { it.score }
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
        val small = byScore.filter { sizes[it.key] == TileSize.SMALL }
        for (card in small.take(small.size % SMALL_PER_BLOCK)) sizes[card.key] = TileSize.MEDIUM
        return sizes
    }

    /** Null when no two resized pieces make a rectangle. */
    private fun pack(pieces: List<Piece>, rows: Int): TileGrid? {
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
            .firstNotNullOfOrNull { place(it, usedRows) }
    }

    /** Fills the grid column by column; in the last column only one-block pieces still fit. */
    private fun place(pieces: List<Piece>, rows: Int): TileGrid? {
        val blocks = pieces.sumOf { it.blocks }
        if (blocks % rows != 0) return null
        val columns = blocks / rows
        val remaining = pieces.toMutableList()
        val taken = mutableSetOf<Pair<Int, Int>>()
        val tiles = mutableListOf<PlacedTile>()
        for (column in 0 until columns) {
            for (row in 0 until rows) {
                if (column to row in taken) continue
                val index = remaining.indexOfFirst { column + it.blocks <= columns }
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
