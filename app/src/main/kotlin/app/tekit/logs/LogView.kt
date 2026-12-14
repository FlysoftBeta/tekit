package app.tekit.logs

/** An event with its logcat lines as indexes into [LogView]'s timeline; [end] is exclusive. */
data class LogViewEvent(
    val event: LogEvent,
    val start: Int,
    val end: Int,
    val nodes: List<Int>,
)

/** Where a row's text is. [order] and [line] locate it in the timeline of [source]. */
data class LogRowRef(
    val source: LogSource,
    val order: Long,
    val line: Int,
    /** True for the row that stands for lines that were not recorded; it has no text. */
    val gap: Boolean,
)

/**
 * The rows of the log stream under one filter.
 *
 * The timeline counts every stored logcat line, shown or not, so events and scroll positions keep
 * their place whatever the filter is. [anchorOf] maps a row to the timeline and [rowAt] back. The
 * rows hold no text; [LogLines] reads it block by block.
 */
class LogView internal constructor(
    private val blocks: List<LogBlockInfo>,
    private val rows: IntArray,
    private val anchors: IntArray,
    val events: List<LogViewEvent>,
    /** The number of stored logcat lines. */
    val length: Int,
    /** The timeline indexes of the first line after each gap. */
    val gaps: List<Int>,
) {
    val rowCount: Int get() = rows.size

    fun row(index: Int): LogRowRef {
        val packed = rows[index]
        val block = blocks[(packed and GAP.inv()) ushr LINE_BITS]
        return LogRowRef(block.source, block.order, packed and LINE_MASK, packed and GAP != 0)
    }

    fun anchorOf(row: Int): Int = anchors[row]

    /** The row of the logcat line at [anchor], or the first shown row after it. */
    fun rowAt(anchor: Int): Int {
        if (rows.isEmpty()) return 0
        val low = firstRowFrom(anchor)
        // Kernel lines and gaps in front of a line share its anchor.
        var row = low
        while (row < rows.size && anchors[row] == anchor) {
            val ref = row(row)
            if (!ref.gap && ref.source == LogSource.LOGCAT) return row
            row++
        }
        return low.coerceAtMost(rows.size - 1)
    }

    /** The rows between two timeline indexes, [end] exclusive. */
    fun rowsBetween(
        start: Int,
        end: Int,
    ): IntRange = firstRowFrom(start) until firstRowFrom(end)

    private fun firstRowFrom(anchor: Int): Int {
        var low = 0
        var high = rows.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (anchors[middle] < anchor) low = middle + 1 else high = middle
        }
        return low
    }

    internal companion object {
        const val LINE_BITS = 12
        const val LINE_MASK = (1 shl LINE_BITS) - 1
        const val GAP = 1 shl 31
    }
}

/**
 * Builds [LogView]s of [buffer]. Blocks that did not change since the last build are not read again
 * while the filter stays the same, so following a live stream costs only its new lines. Not
 * thread-safe; one caller builds at a time.
 */
class LogViewBuilder(private val buffer: LogBuffer) {
    private class Scan(
        val count: Int,
        val nodes: Set<Int>,
        val lines: IntArray,
        val times: LongArray,
    )

    private var filter: LogFilter? = null
    private var scans = HashMap<Pair<LogSource, Long>, Scan>()

    /**
     * Builds the view of the whole stream, or only of the blocks [only] covers. [checkActive] runs
     * once per block that is read and may throw to end the build.
     */
    fun build(
        newFilter: LogFilter,
        events: List<LogEvent>,
        only: LogEvent? = null,
        checkActive: () -> Unit = {},
    ): LogView {
        if (filter != newFilter) scans = HashMap()
        filter = newFilter
        val timeline = buffer.blocks(LogSource.LOGCAT)
        val logcat = if (only == null) timeline else timeline.filter { it.order in only.start.block..only.end.block }
        val kernelFrom = logcat.firstOrNull()?.let { timeBefore(timeline, timeline.indexOf(it)) } ?: Long.MIN_VALUE
        val kernelTo = logcat.lastOrNull()?.let { timeBefore(timeline, timeline.indexOf(it) + 1) } ?: Long.MAX_VALUE
        val kernel = if (LogSource.DMESG in newFilter.sources) buffer.blocks(LogSource.DMESG) else emptyList()
        val nodes = HashMap<Long, MutableSet<Int>>()
        for (event in events) {
            for (node in event.nodes) nodes.getOrPut(node.position.block) { HashSet() } += node.position.line
        }

        val next = HashMap<Pair<LogSource, Long>, Scan>()
        fun scan(block: LogBlockInfo): Scan {
            val shown = if (block.source == LogSource.LOGCAT) nodes[block.order].orEmpty() else emptySet()
            val key = block.source to block.order
            val known = scans[key]?.takeIf { it.count == block.count && it.nodes == shown }
            return (known ?: read(block, newFilter, shown, checkActive)).also { next[key] = it }
        }

        val out = Rows()
        val kernelRows = KernelRows(kernel, logcat.size, ::scan)
        kernelRows.skip(kernelFrom)
        val offsets = HashMap<Long, Int>()
        val gaps = ArrayList<Int>()
        var offset = 0
        logcat.forEachIndexed { index, block ->
            offsets[block.order] = offset
            if (block.gapBefore && index > 0) {
                kernelRows.emit(timeBefore(logcat, index), offset - 1, out)
                gaps += offset
                out.gap(index, offset)
            }
            val scan = scan(block)
            for (i in scan.lines.indices) {
                kernelRows.emit(scan.times[i], offset + scan.lines[i], out)
                out.add(index, scan.lines[i], offset + scan.lines[i])
            }
            offset += block.count
        }
        kernelRows.emit(kernelTo, (offset - 1).coerceAtLeast(0), out)
        scans = next

        fun indexOf(position: LogPosition): Int? = offsets[position.block]?.plus(position.line)
        val viewEvents = events.mapNotNull { event ->
            val start = indexOf(event.start) ?: return@mapNotNull null
            val end = indexOf(event.end) ?: return@mapNotNull null
            LogViewEvent(event, start, maxOf(end, start) + 1, event.nodes.mapNotNull { indexOf(it.position) })
        }
        return LogView(logcat + kernel, out.rows(), out.anchors(), viewEvents, offset, gaps)
    }

    /** Where the kernel lines of [blocks] at [index] begin: in the middle of the pause before it. */
    private fun timeBefore(
        blocks: List<LogBlockInfo>,
        index: Int,
    ): Long {
        if (index == 0) return Long.MIN_VALUE
        if (index == blocks.size) return Long.MAX_VALUE
        val previous = blocks[index - 1].lastTime
        return previous + (blocks[index].firstTime - previous) / 2
    }

    private fun read(
        block: LogBlockInfo,
        filter: LogFilter,
        nodes: Set<Int>,
        checkActive: () -> Unit,
    ): Scan {
        checkActive()
        val records = buffer.read(block.source, block.order).take(block.count)
        val lines = records.indices.filter { it in nodes || filter.matches(block.source, records[it]) }
        return Scan(
            count = block.count,
            nodes = nodes,
            lines = lines.toIntArray(),
            times = LongArray(lines.size) { records[lines[it]].time },
        )
    }

    /** Hands out the kernel lines in time order. */
    private class KernelRows(
        private val blocks: List<LogBlockInfo>,
        private val firstBlock: Int,
        private val scan: (LogBlockInfo) -> Scan,
    ) {
        private var block = 0
        private var line = 0
        private var current: Scan? = null

        fun skip(until: Long) = emit(until, 0, null)

        fun emit(
            until: Long,
            anchor: Int,
            out: Rows?,
        ) {
            while (block < blocks.size) {
                val scan = current ?: scan(blocks[block]).also { current = it }
                if (line == scan.lines.size) {
                    block++
                    line = 0
                    current = null
                    continue
                }
                if (scan.times[line] > until) return
                out?.add(firstBlock + block, scan.lines[line], anchor)
                line++
            }
        }
    }

    private class Rows {
        private var rows = IntArray(INITIAL_ROWS)
        private var anchors = IntArray(INITIAL_ROWS)
        private var size = 0

        fun add(
            block: Int,
            line: Int,
            anchor: Int,
        ) = push((block shl LogView.LINE_BITS) or line, anchor)

        /** Adjacent gaps and a gap in front of the first row are not shown. */
        fun gap(
            block: Int,
            anchor: Int,
        ) {
            if (size > 0 && rows[size - 1] and LogView.GAP == 0) {
                push((block shl LogView.LINE_BITS) or LogView.GAP, anchor)
            }
        }

        private fun push(
            row: Int,
            anchor: Int,
        ) {
            if (size == rows.size) {
                rows = rows.copyOf(size * 2)
                anchors = anchors.copyOf(size * 2)
            }
            rows[size] = row
            anchors[size] = anchor
            size++
        }

        /** A gap with nothing after it is not shown either. */
        private val shownSize: Int
            get() = if (size > 0 && rows[size - 1] and LogView.GAP != 0) size - 1 else size

        fun rows(): IntArray = rows.copyOf(shownSize)

        fun anchors(): IntArray = anchors.copyOf(shownSize)
    }

    private companion object {
        const val INITIAL_ROWS = 1024
    }
}

/** Reads the records of rows, keeping the most recently used blocks. */
class LogLines(private val buffer: LogBuffer) {
    private val blocks = object : LinkedHashMap<Pair<LogSource, Long>, List<LogRecord>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Pair<LogSource, Long>, List<LogRecord>>): Boolean =
            size > MAX_BLOCKS
    }

    /** The record of [row] when its block is at hand. */
    @Synchronized
    fun peek(row: LogRowRef): LogRecord? = blocks[row.source to row.order]?.getOrNull(row.line)

    /** The record of [row], or null when it was dropped meanwhile. */
    fun load(row: LogRowRef): LogRecord? {
        peek(row)?.let { return it }
        val records = buffer.read(row.source, row.order)
        synchronized(this) { blocks[row.source to row.order] = records }
        return records.getOrNull(row.line)
    }

    private companion object {
        const val MAX_BLOCKS = 48
    }
}
