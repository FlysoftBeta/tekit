package app.tekit.logs

import kotlin.math.sqrt

/** One event as a vertical bar; coordinates are in the unit of the layout. */
data class LogBar(
    val event: LogViewEvent,
    val lane: Int,
    val top: Float,
    val bottom: Float,
    val nodes: List<Float>,
)

/**
 * The vertical axis of the event bars.
 *
 * Every start, node and end of an event is a fixed point, and the stretch between two of them grows
 * with the square root of its line count within bounds. A handful of lines stays tappable and a long
 * stretch does not push the rest away. A gap has a constant height. Bars that overlap are placed in
 * different lanes.
 */
class LogWaterfall(view: LogView) {
    private val indexes: IntArray
    private val offsets: FloatArray
    val bars: List<LogBar>
    val laneCount: Int

    /** The top and bottom of every gap. */
    val gaps: List<ClosedFloatingPointRange<Float>>
    val height: Float

    init {
        val gapIndexes = view.gaps.toSet()
        val points = sortedSetOf(0, view.length)
        points += gapIndexes
        for (event in view.events) {
            points += event.start
            points += event.end
            points += event.nodes
        }
        val indexes = ArrayList<Int>()
        val offsets = ArrayList<Float>()
        val gaps = ArrayList<ClosedFloatingPointRange<Float>>()
        var y = 0f
        for (point in points) {
            indexes.lastOrNull()?.let { previous ->
                y += (STRETCH_SCALE * sqrt((point - previous).toFloat())).coerceIn(MIN_STRETCH, MAX_STRETCH)
            }
            indexes += point
            offsets += y
            if (point in gapIndexes) {
                gaps += y..(y + GAP_HEIGHT)
                y += GAP_HEIGHT
                indexes += point
                offsets += y
            }
        }
        this.indexes = indexes.toIntArray()
        this.offsets = offsets.toFloatArray()
        this.gaps = gaps
        height = y
        val laneEnds = ArrayList<Float>()
        bars = view.events.sortedWith(compareBy({ it.start }, { it.event.id })).map { event ->
            val top = offsetOf(event.start)
            val bottom = endOffsetOf(event.end)
            var lane = laneEnds.indexOfFirst { it < top }
            if (lane < 0) {
                lane = laneEnds.size
                laneEnds += bottom
            } else {
                laneEnds[lane] = bottom
            }
            LogBar(event, lane, top, bottom, event.nodes.map(::offsetOf))
        }
        laneCount = laneEnds.size
    }

    /** The offset of a line; the first line after a gap lies below it. */
    fun offsetOf(index: Int): Float {
        val low = pointAfter(index) - 1
        return if (low < 0) 0f else between(low, low + 1, index)
    }

    /** The offset of an exclusive end, which lies above a gap that follows it. */
    fun endOffsetOf(index: Int): Float {
        var high = pointAfter(index)
        while (high > 0 && indexes[high - 1] == index) high--
        return if (high == indexes.size) height else between(high - 1, high, index)
    }

    /** The line at [offset]; inside a gap it is the first line after it. */
    fun indexAt(offset: Float): Int {
        val found = offsets.binarySearch(offset)
        val low = (if (found >= 0) found else -found - 2).coerceAtLeast(0)
        if (low + 1 >= offsets.size) return indexes.last()
        val share = ((offset - offsets[low]) / (offsets[low + 1] - offsets[low])).coerceIn(0f, 1f)
        return indexes[low] + ((indexes[low + 1] - indexes[low]) * share).toInt()
    }

    /** The first point beyond [index]. */
    private fun pointAfter(index: Int): Int {
        var low = 0
        var high = indexes.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (indexes[middle] <= index) low = middle + 1 else high = middle
        }
        return low
    }

    private fun between(
        low: Int,
        high: Int,
        index: Int,
    ): Float {
        if (low < 0) return offsets[high]
        if (high >= indexes.size || indexes[high] == indexes[low]) return offsets[low]
        val share = (index - indexes[low]).toFloat() / (indexes[high] - indexes[low])
        return offsets[low] + (offsets[high] - offsets[low]) * share
    }

    private companion object {
        const val STRETCH_SCALE = 4f
        const val MIN_STRETCH = 16f
        const val MAX_STRETCH = 112f
        const val GAP_HEIGHT = 24f
    }
}
