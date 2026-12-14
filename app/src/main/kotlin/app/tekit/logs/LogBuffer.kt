package app.tekit.logs

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.BitSet
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * One stored block as readers see it. [order] identifies it within [source]; [count] grows while it
 * is the live block. [gapBefore] is true when log lines before it were not recorded.
 */
data class LogBlockInfo(
    val source: LogSource,
    val order: Long,
    val count: Int,
    val firstTime: Long,
    val lastTime: Long,
    val gapBefore: Boolean,
)

/** Consecutive records that are not stored, and whether their neighbours on either side are. */
data class LogRun(
    val records: List<LogRecord>,
    val joinsPrevious: Boolean,
    val joinsNext: Boolean,
)

/**
 * The log stream on disk: one file of fixed-size blocks, holding whole records only.
 *
 * Each source has its own timeline, ordered by block. A logcat segment is written with [record] and
 * ended with [endSegment]; [insert] puts older lines into a gap. When no block is free the block at
 * the oldest end of the timelines is dropped, so the file never outgrows its capacity and what
 * remains always starts with a whole line. Events are kept in the same file as a table that is
 * rewritten as a whole.
 *
 * A block's payload is written before the header that covers it, so an interrupted write leaves the
 * previous content of that block. All methods may be called from any thread.
 */
class LogBuffer private constructor(
    private val file: RandomAccessFile,
    capacityBytes: Long,
) : Closeable {
    private class Block(
        val slot: Int,
        var header: LogBlockHeader,
    )

    private class Live(
        val block: Block,
        val builder: LogBlockBuilder,
    ) {
        var flushedBytes = 0
    }

    private val timelines = LogSource.entries.associateWith { ArrayList<Block>() }
    private val logcat get() = timelines.getValue(LogSource.LOGCAT)
    private val used = BitSet()
    private var slots = slotsOf(capacityBytes)
    private var live: Live? = null
    private var continuing = false
    private var table = emptyList<Int>()
    private var tableGeneration = 0L
    private var events = emptyList<LogEvent>()

    init {
        load()
        resize(capacityBytes)
    }

    val capacityBytes: Long
        @Synchronized get() = slots.toLong() * BLOCK_BYTES

    /** Appends to the logcat segment, opening one when the last was ended. */
    @Synchronized
    fun record(records: List<LogRecord>) {
        for (record in records) {
            if (live?.builder?.add(record) == true) continue
            sealLive()
            val builder = LogBlockBuilder(record).apply { add(record) }
            val slot = allocate(Long.MAX_VALUE) ?: throw IOException("the log buffer has no free block")
            val order = (logcat.lastOrNull()?.header?.order ?: 0L) + ORDER_STRIDE
            val flags = if (continuing) JOINS_PREVIOUS else 0
            val block = Block(slot, builder.header(LogSource.LOGCAT.ordinal, flags, order))
            logcat += block
            live = Live(block, builder)
            continuing = true
        }
        updateLiveHeader()
    }

    private fun updateLiveHeader() {
        val current = live ?: return
        val header = current.block.header
        current.block.header = current.builder.header(header.kind, header.flags, header.order)
    }

    /** Writes the live block's new records to the file. */
    @Synchronized
    fun flush() {
        val current = live ?: return
        if (current.flushedBytes == current.builder.payloadBytes) return
        updateLiveHeader()
        write(current.block, current.builder.bytes(current.flushedBytes), current.flushedBytes)
        current.flushedBytes = current.builder.payloadBytes
    }

    /**
     * Stores what is missing of [records], consecutive system buffer lines that end with the newest
     * one when [continues] is set, which lets the next [record] follow them without a gap.
     */
    @Synchronized
    fun fill(
        records: List<LogRecord>,
        continues: Boolean = true,
    ) {
        if (records.isEmpty()) return
        val before = continuing
        uncovered(records).forEach { insert(LogSource.LOGCAT, it) }
        continuing = continues || before
    }

    /** Ends the logcat segment; the next [record] leaves a gap unless [fill] closes it first. */
    @Synchronized
    fun endSegment() {
        sealLive()
        continuing = false
    }

    /**
     * Stores [run] at its time in [source]'s timeline. At the end of the logcat timeline it opens a
     * segment that [record] continues. Lines older than everything kept are left out when the
     * buffer is full.
     */
    @Synchronized
    fun insert(
        source: LogSource,
        run: LogRun,
    ) {
        if (run.records.isEmpty()) return
        val chunks = pack(run.records)
        val timeline = timelines.getValue(source)
        var next = timeline.indexOfFirst { it.header.firstTime > chunks.first().firstTime }
        if (next < 0) next = timeline.size
        val atEnd = next == timeline.size
        if (atEnd && source == LogSource.LOGCAT) {
            sealLive()
            continuing = true
        }
        val previousOrder = timeline.getOrNull(next - 1)?.header?.order
        val nextOrder = timeline.getOrNull(next)?.header?.order
        val step = if (previousOrder != null && nextOrder != null) {
            (nextOrder - previousOrder) / (chunks.size + 1)
        } else {
            ORDER_STRIDE
        }
        if (step <= 0) return
        val first = when {
            previousOrder != null -> previousOrder + step
            nextOrder != null -> nextOrder - step * chunks.size
            else -> ORDER_STRIDE
        }
        // Newest first: what does not fit is the oldest part.
        for (index in chunks.indices.reversed()) {
            val chunk = chunks[index]
            val slot = allocate(chunk.lastTime) ?: return
            var flags = 0
            if (index > 0 || run.joinsPrevious) flags = flags or JOINS_PREVIOUS
            if (index < chunks.lastIndex || run.joinsNext) flags = flags or JOINS_NEXT
            val block = Block(slot, chunk.header(source.ordinal, flags, first + step * index))
            val at = timeline.indexOfFirst { it.header.order > block.header.order }
            timeline.add(if (at < 0) timeline.size else at, block)
            write(block, chunk.bytes())
        }
    }

    /**
     * The parts of [records] the logcat timeline does not hold. [records] are consecutive lines of
     * the system buffer, oldest first; a line inside a stored stretch counts as stored, and at the
     * edges of a stretch lines of the same millisecond are compared by text.
     */
    @Synchronized
    fun uncovered(records: List<LogRecord>): List<LogRun> {
        if (records.isEmpty()) return emptyList()
        val from = records.minOf { it.time }
        val to = records.maxOf { it.time }
        val stretches = stretches().filter { it.last >= from && it.first <= to }
        val edges = HashMap<LogRecord, Int>()
        for (stretch in stretches) {
            for (block in setOf(stretch.blocks.first(), stretch.blocks.last())) {
                for (record in read(block).orEmpty()) {
                    if (record.time != stretch.first && record.time != stretch.last) continue
                    edges.merge(record, 1, Int::plus)
                }
            }
        }
        fun stored(record: LogRecord): Boolean {
            if (stretches.any { record.time > it.first && record.time < it.last }) return true
            val left = edges[record] ?: return false
            if (left == 1) edges.remove(record) else edges[record] = left - 1
            return true
        }
        val runs = ArrayList<LogRun>()
        var current = ArrayList<LogRecord>()
        var afterStored = false
        for (record in records) {
            if (stored(record)) {
                if (current.isNotEmpty()) runs += LogRun(current, afterStored, joinsNext = true)
                current = ArrayList()
                afterStored = true
                continue
            }
            // A stretch between two lines that the system buffer dropped meanwhile splits the run.
            val last = current.lastOrNull()
            if (last != null && stretches.any { it.first > last.time && it.last < record.time }) {
                runs += LogRun(current, afterStored, joinsNext = false)
                current = ArrayList()
                afterStored = false
            }
            current += record
        }
        if (current.isNotEmpty()) runs += LogRun(current, afterStored, joinsNext = false)
        return runs
    }

    /** The blocks of [source], oldest first. */
    @Synchronized
    fun blocks(source: LogSource): List<LogBlockInfo> {
        val timeline = timelines.getValue(source)
        return timeline.mapIndexed { index, block ->
            val header = block.header
            LogBlockInfo(
                source = source,
                order = header.order,
                count = header.count,
                firstTime = header.firstTime,
                lastTime = header.lastTime,
                gapBefore = index > 0 && !joined(timeline[index - 1], block),
            )
        }
    }

    /** The records of one block; empty when it was dropped or cannot be read back. */
    @Synchronized
    fun read(
        source: LogSource,
        order: Long,
    ): List<LogRecord> {
        val timeline = timelines.getValue(source)
        val index = timeline.binarySearchBy(order) { it.header.order }
        return if (index < 0) emptyList() else read(timeline[index]).orEmpty()
    }

    /** The newest logcat position, or null while nothing is stored. */
    @Synchronized
    fun lastPosition(): LogPosition? =
        logcat.lastOrNull()?.let { LogPosition(it.header.order, (it.header.count - 1).coerceAtLeast(0)) }

    /** The first logcat position at or after [time], or the newest position when there is none. */
    @Synchronized
    fun positionAt(time: Long): LogPosition? {
        val block = logcat.firstOrNull { it.header.lastTime >= time } ?: return lastPosition()
        val line = read(block).orEmpty().indexOfFirst { it.time >= time }
        return LogPosition(block.header.order, line.coerceAtLeast(0))
    }

    /** The position of a stored logcat record, or the nearest one when it is not stored. */
    @Synchronized
    fun positionOf(record: LogRecord): LogPosition? {
        for (block in logcat) {
            if (record.time !in block.header.firstTime..block.header.lastTime) continue
            val line = read(block).orEmpty().indexOf(record)
            if (line >= 0) return LogPosition(block.header.order, line)
        }
        return positionAt(record.time)
    }

    /** The events that still have lines, oldest first; a start that was dropped moves to the oldest line. */
    @Synchronized
    fun events(): List<LogEvent> {
        val oldest = logcat.firstOrNull()?.let { LogPosition(it.header.order, 0) } ?: return emptyList()
        return events.filter { it.end >= oldest }.map { event ->
            if (event.start >= oldest) {
                event
            } else {
                event.copy(start = oldest, nodes = event.nodes.filter { it.position >= oldest })
            }
        }
    }

    /** Replaces the event table; only the newest [MAX_EVENTS] are kept. */
    @Synchronized
    fun saveEvents(newEvents: List<LogEvent>) {
        events = newEvents.takeLast(MAX_EVENTS)
        events = events()
        val text = JSON.encodeToString(EVENTS, events).toByteArray(Charsets.UTF_8)
        val parts = (text.indices step LogBlockBuilder.CAPACITY).map { from ->
            text.copyOfRange(from, minOf(from + LogBlockBuilder.CAPACITY, text.size))
        }
        val generation = tableGeneration + 1
        val written = ArrayList<Int>()
        try {
            parts.forEachIndexed { index, bytes ->
                val slot = allocate(Long.MAX_VALUE) ?: throw IOException("the log buffer has no free block")
                written += slot
                val header = LogBlockHeader(
                    kind = EVENT_TABLE,
                    flags = 0,
                    order = generation,
                    baseTime = parts.size.toLong(),
                    firstTime = 0,
                    lastTime = 0,
                    count = index,
                    payloadBytes = bytes.size,
                    payloadCrc = LogBlockHeader.crc(bytes),
                )
                write(Block(slot, header), bytes)
            }
        } catch (failure: IOException) {
            written.forEach(used::clear)
            throw failure
        }
        val old = table
        table = written
        tableGeneration = generation
        old.forEach(::free)
    }

    /** Changes the capacity in place; a smaller one drops the oldest blocks. */
    @Synchronized
    fun resize(capacityBytes: Long) {
        val target = slotsOf(capacityBytes)
        while (used.cardinality() > target) {
            if (!evictOldest(Long.MAX_VALUE)) break
        }
        slots = target
        for (block in timelines.values.flatten()) {
            if (block.slot <= target) continue
            move(block)
        }
        if (table.any { it > target }) saveEvents(events)
        val length = (target + 1L) * BLOCK_BYTES
        if (file.length() > length) file.setLength(length)
    }

    /** Drops every block and event. */
    @Synchronized
    fun clear() {
        live = null
        continuing = false
        timelines.values.forEach { it.clear() }
        events = emptyList()
        table = emptyList()
        used.clear()
        file.setLength(BLOCK_BYTES.toLong())
    }

    @Synchronized
    override fun close() {
        file.use { flush() }
    }

    private class Stretch(
        val blocks: List<Block>,
    ) {
        val first = blocks.minOf { it.header.firstTime }
        val last = blocks.maxOf { it.header.lastTime }
    }

    private fun stretches(): List<Stretch> {
        val result = ArrayList<MutableList<Block>>()
        for (block in logcat) {
            val previous = result.lastOrNull()
            if (previous != null && joined(previous.last(), block)) previous += block else result += mutableListOf(block)
        }
        return result.map(::Stretch)
    }

    private fun joined(
        previous: Block,
        next: Block,
    ): Boolean = previous.header.flags and JOINS_NEXT != 0 || next.header.flags and JOINS_PREVIOUS != 0

    private fun pack(records: List<LogRecord>): List<LogBlockBuilder> {
        val chunks = ArrayList<LogBlockBuilder>()
        for (record in records) {
            if (chunks.lastOrNull()?.add(record) == true) continue
            chunks += LogBlockBuilder(record).apply { add(record) }
        }
        return chunks
    }

    private fun sealLive() {
        flush()
        live = null
    }

    /** A free slot, making room by dropping a block older than [time]; null when there is none. */
    private fun allocate(time: Long): Int? {
        if (used.cardinality() >= slots && !evictOldest(time)) return null
        // Slot 0 holds the file header.
        return used.nextClearBit(0).also(used::set) + 1
    }

    private fun evictOldest(time: Long): Boolean {
        val timeline = timelines.values
            .filter { it.isNotEmpty() && it.first() !== live?.block }
            .minByOrNull { it.first().header.lastTime } ?: return false
        if (timeline.first().header.lastTime >= time) return false
        free(timeline.removeAt(0).slot)
        return true
    }

    private fun free(slot: Int) {
        file.seek(offset(slot))
        file.write(ByteArray(LogBlockHeader.BYTES))
        used.clear(slot - 1)
    }

    /** Moves a block that lies beyond the capacity into a free slot. */
    private fun move(block: Block) {
        flush()
        val payload = payload(block)
        val slot = used.nextClearBit(0) + 1
        used.set(slot - 1)
        val moved = Block(slot, block.header)
        write(moved, payload)
        val timeline = timelines.values.first { block in it }
        timeline[timeline.indexOf(block)] = moved
        live?.takeIf { it.block === block }?.let { current ->
            live = Live(moved, current.builder).also { it.flushedBytes = current.flushedBytes }
        }
        free(block.slot)
    }

    private fun write(
        block: Block,
        bytes: ByteArray,
        at: Int = 0,
    ) {
        file.seek(offset(block.slot) + LogBlockHeader.BYTES + at)
        file.write(bytes)
        file.seek(offset(block.slot))
        file.write(block.header.encode())
    }

    private fun read(block: Block): List<LogRecord>? {
        val current = live
        val payload = if (current != null && current.block === block) current.builder.bytes() else payload(block)
        return LogBlockBuilder.decode(block.header, payload)
    }

    private fun payload(block: Block): ByteArray {
        val bytes = ByteArray(block.header.payloadBytes)
        file.seek(offset(block.slot) + LogBlockHeader.BYTES)
        file.readFully(bytes)
        return bytes
    }

    private fun load() {
        val length = file.length()
        if (length < BLOCK_BYTES) {
            file.setLength(0)
            file.write(FILE_MAGIC)
            file.setLength(BLOCK_BYTES.toLong())
            return
        }
        val magic = ByteArray(FILE_MAGIC.size)
        file.seek(0)
        file.readFully(magic)
        if (!magic.contentEquals(FILE_MAGIC)) throw IOException("the file is not a tekit log buffer")
        val tables = ArrayList<Block>()
        val header = ByteArray(LogBlockHeader.BYTES)
        for (slot in 1 until (length + BLOCK_BYTES - 1) / BLOCK_BYTES) {
            if (length - slot * BLOCK_BYTES < LogBlockHeader.BYTES) break
            file.seek(slot * BLOCK_BYTES)
            file.readFully(header)
            val decoded = LogBlockHeader.decode(header) ?: continue
            if (slot * BLOCK_BYTES + LogBlockHeader.BYTES + decoded.payloadBytes > length) continue
            val block = Block(slot.toInt(), decoded)
            if (decoded.kind == EVENT_TABLE) {
                tables += block
            } else {
                timelines[LogSource.entries.getOrNull(decoded.kind)]?.add(block)
            }
        }
        for (timeline in timelines.values) {
            // An interrupted move leaves the same block in two slots.
            val ordered = timeline.sortedBy { it.header.order }.distinctBy { it.header.order }
            timeline.clear()
            timeline += ordered
            ordered.forEach { used.set(it.slot - 1) }
        }
        loadEvents(tables)
    }

    private fun loadEvents(blocks: List<Block>) {
        tableGeneration = blocks.maxOfOrNull { it.header.order } ?: 0L
        val generations = blocks.groupBy { it.header.order }.toSortedMap(reverseOrder())
        for (parts in generations.values) {
            val ordered = parts.sortedBy { it.header.count }.distinctBy { it.header.count }
            if (ordered.size.toLong() != ordered.first().header.baseTime) continue
            val bytes = ordered.map { part ->
                payload(part).takeIf { LogBlockHeader.crc(it) == part.header.payloadCrc }
            }
            if (null in bytes) continue
            val text = bytes.filterNotNull().fold(ByteArray(0), ByteArray::plus).toString(Charsets.UTF_8)
            // The process that had these events open is gone.
            events = try {
                JSON.decodeFromString(EVENTS, text).map { it.copy(open = false) }
            } catch (failure: SerializationException) {
                continue
            }
            table = ordered.map { it.slot }
            table.forEach { used.set(it - 1) }
            return
        }
    }

    companion object {
        private const val BLOCK_BYTES = LogBlockBuilder.BLOCK_BYTES
        private const val JOINS_PREVIOUS = 1
        private const val JOINS_NEXT = 2
        private const val EVENT_TABLE = 0x40

        /** Leaves room between two segments for the blocks of later inserts. */
        private const val ORDER_STRIDE = 1L shl 32
        private const val MIN_SLOTS = 8
        const val MAX_EVENTS = 1_000

        private val FILE_MAGIC = "TEKITLOG1\n".toByteArray(Charsets.US_ASCII)
        private val EVENTS = ListSerializer(LogEvent.serializer())
        private val JSON = Json

        /**
         * Opens or creates the buffer at [file].
         *
         * @throws IOException when the file cannot be used or holds something else.
         */
        fun open(
            file: File,
            capacityBytes: Long,
        ): LogBuffer {
            file.parentFile?.mkdirs()
            val access = RandomAccessFile(file, "rw")
            return try {
                LogBuffer(access, capacityBytes)
            } catch (failure: IOException) {
                access.close()
                throw failure
            }
        }

        private fun slotsOf(capacityBytes: Long): Int =
            (capacityBytes / BLOCK_BYTES).toInt().coerceAtLeast(MIN_SLOTS)

        private fun offset(slot: Int): Long = slot.toLong() * BLOCK_BYTES
    }
}
