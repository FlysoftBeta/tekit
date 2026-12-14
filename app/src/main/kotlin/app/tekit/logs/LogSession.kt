package app.tekit.logs

import app.tekit.state.LogCollectConfig
import app.tekit.state.LogWindow

/** The identity of one trigger: a reason and, for keyword/preset triggers, its value. */
internal data class LogTriggerKey(
    val reason: LogReason,
    val trigger: String?,
) {
    /** The key of this trigger in [LogCollectConfig.windows]. */
    val configName: String get() = if (trigger == null) reason.name else "${reason.name}:$trigger"
}

internal fun LogCollectConfig.windowOf(key: LogTriggerKey): LogWindow = windows[key.configName] ?: LogWindow()

/** An event whose whole-buffer lookback still has to be read; its lines end at [until]. */
internal data class LogDumpRequest(
    val eventId: Long,
    val until: Long,
)

/**
 * Decides which lines of the system log are stored and keeps the events.
 *
 * Lines only pass through a bounded lookback until something triggers. A trigger stores the lines
 * before it and opens an event that records until its line count after the trigger is used up;
 * recording goes on until the last open event ends. A trigger whose event is still open adds a node
 * to it and starts its count again. Every stored line exists once in [buffer], however many events
 * cover it.
 *
 * The class has no Android dependency; [LogCollector] feeds it from the daemon's streams. All
 * methods may be called from any thread.
 */
internal class LogSession(private val buffer: LogBuffer) {
    private class Window(
        val key: LogTriggerKey,
        var remaining: Int,
        /** The start of the kernel lines this event wants. */
        val kernelFrom: Long,
    )

    private var config = LogCollectConfig()
    private var matcher = KeywordMatcher(emptyList())
    private val lookback = ArrayDeque<LogRecord>()
    private var lookbackChars = 0
    private var events = buffer.events()
    private val windows = LinkedHashMap<Long, Window>()
    private val dumpRequests = ArrayList<LogDumpRequest>()
    private val kernelRanges = ArrayList<LongRange>()
    private var kernelSeen = HashSet<String>()
    private var linesDirty = false
    private var eventsDirty = false
    private var lineWrites = 0

    val isRecording: Boolean
        @Synchronized get() = windows.isNotEmpty()

    @Synchronized
    fun configure(newConfig: LogCollectConfig) {
        config = newConfig
        matcher = KeywordMatcher(newConfig.keywords, newConfig.presets)
    }

    /**
     * Starts with [backlog], everything the system buffer held when the stream opened. Its lines may
     * have been seen by an earlier stream, so a trigger an event already has a node for is skipped.
     * The boot trigger fires at the end of the backlog, once per boot.
     */
    @Synchronized
    fun begin(
        backlog: List<LogRecord>,
        bootTime: Long,
    ) {
        seedKernelLines(bootTime)
        lookback.clear()
        lookbackChars = 0
        backlog.takeLast(MAX_LOOKBACK_LINES).forEach(::remember)
        if (backlog.isEmpty()) return
        val known = events.flatMapTo(HashSet()) { event ->
            event.nodes.map { LogTriggerKey(event.reason, event.trigger) to it.time }
        }
        val plans = ArrayList<Plan>()
        fun plan(index: Int, key: LogTriggerKey) {
            val window = windowOf(key)
            val open = plans.lastOrNull { it.key == key && it.end >= index }
            if (open != null) {
                open.nodes += index
                open.end = index + window.after
                return
            }
            val start = window.before?.let { (index - it).coerceAtLeast(0) } ?: 0
            plans += Plan(key, start, index + window.after, mutableListOf(index), window)
        }
        backlog.forEachIndexed { index, record ->
            val match = matcher.match(record.text) ?: return@forEachIndexed
            val key = LogTriggerKey(match.reason, match.trigger)
            if (key to record.time !in known) plan(index, key)
        }
        val booted = events.any { event -> event.reason == LogReason.BOOT && event.nodes.any { it.time >= bootTime } }
        if (config.bootTrigger && !booted) plan(backlog.lastIndex, LogTriggerKey(LogReason.BOOT, null))
        store(backlog, plans)
    }

    private class Plan(
        val key: LogTriggerKey,
        val start: Int,
        /** The last line of the window; beyond the backlog when it is still open. */
        var end: Int,
        val nodes: MutableList<Int>,
        val window: LogWindow,
    )

    private fun store(
        backlog: List<LogRecord>,
        plans: List<Plan>,
    ) {
        for (plan in plans) {
            val end = minOf(plan.end, backlog.lastIndex)
            buffer.fill(backlog.subList(plan.start, end + 1), continues = plan.end > backlog.lastIndex)
        }
        // Positions are read once every line is in, since a later plan may insert before an earlier one.
        for (plan in plans) {
            val end = minOf(plan.end, backlog.lastIndex)
            val from = if (plan.window.before == null) Long.MIN_VALUE else backlog[plan.start].time
            kernelRanges += from..backlog[end].time
            val start = buffer.positionOf(backlog[plan.start]) ?: continue
            val id = addEvent(
                key = plan.key,
                start = start,
                end = buffer.positionOf(backlog[end]) ?: start,
                nodes = plan.nodes.mapNotNull { index ->
                    buffer.positionOf(backlog[index])?.let { LogNode(backlog[index].time, it) }
                },
                open = plan.end > backlog.lastIndex,
            )
            if (plan.end > backlog.lastIndex) {
                windows[id] = Window(plan.key, plan.end - backlog.lastIndex, from)
            }
        }
    }

    /** Takes one live line; returns true when it triggered something or ended an event. */
    @Synchronized
    fun onLine(record: LogRecord): Boolean {
        remember(record)
        var changed = false
        if (windows.isNotEmpty()) {
            buffer.record(listOf(record))
            linesDirty = true
            windows.values.forEach { it.remaining -= 1 }
        }
        matcher.match(record.text)?.let { match ->
            trigger(LogTriggerKey(match.reason, match.trigger))
            changed = true
        }
        return closeFinished() || changed
    }

    /** Triggers now at the newest line; returns false when no line has been seen yet. */
    @Synchronized
    fun captureNow(): Boolean {
        if (lookback.isEmpty()) return false
        trigger(LogTriggerKey(LogReason.MANUAL, null))
        return true
    }

    private fun trigger(key: LogTriggerKey) {
        val window = windowOf(key)
        val now = lookback.last().time
        val open = windows.entries.firstOrNull { it.value.key == key }
        if (open != null) {
            open.value.remaining = window.after
            val position = buffer.lastPosition() ?: return
            update(open.key) { event ->
                if (event.nodes.size >= MAX_NODES) event else event.copy(nodes = event.nodes + LogNode(now, position))
            }
            return
        }
        // The triggering line is the newest of the lookback.
        val lines = lookback.takeLast(window.before?.plus(1) ?: lookback.size)
        buffer.fill(lines)
        val end = buffer.lastPosition() ?: return
        val from = if (window.before == null) Long.MIN_VALUE else lines.first().time
        val id = addEvent(
            key = key,
            start = buffer.positionOf(lines.first()) ?: end,
            end = end,
            nodes = listOf(LogNode(now, end)),
            open = true,
        )
        windows[id] = Window(key, window.after, from)
        if (window.before == null) dumpRequests += LogDumpRequest(id, now)
    }

    /** Stores what the whole logcat buffer, [dump], still has before the event of [request]. */
    @Synchronized
    fun extend(
        request: LogDumpRequest,
        dump: List<LogRecord>,
    ) {
        val lines = dump.filter { it.time <= request.until }
        if (lines.isEmpty() || events.none { it.id == request.eventId }) return
        buffer.fill(lines, continues = false)
        val start = buffer.positionOf(lines.first()) ?: return
        update(request.eventId) { if (start < it.start) it.copy(start = start) else it }
    }

    /** The whole-buffer lookbacks asked for since the last call. */
    @Synchronized
    fun takeDumpRequests(): List<LogDumpRequest> = dumpRequests.toList().also { dumpRequests.clear() }

    /**
     * The times whose kernel lines events want, empty when there are none. The ranges are handed out
     * once, so the caller takes them before it reads the snapshot for [onKernelLines].
     */
    @Synchronized
    fun takeKernelRanges(): List<LongRange> =
        (kernelRanges + windows.values.map { it.kernelFrom..Long.MAX_VALUE }).also { kernelRanges.clear() }

    /** Stores the lines of one converted dmesg snapshot that lie in [ranges] and are not stored yet. */
    @Synchronized
    fun onKernelLines(
        ranges: List<LongRange>,
        lines: List<LogRecord>,
    ) {
        var run = ArrayList<LogRecord>()
        fun flush() {
            if (run.isEmpty()) return
            buffer.insert(LogSource.DMESG, LogRun(run, joinsPrevious = false, joinsNext = false))
            run = ArrayList()
        }
        for (line in lines) {
            // The text starts with the kernel timestamp, so equal text is the same line.
            if (ranges.any { line.time in it } && kernelSeen.add(line.text)) run += line else flush()
        }
        flush()
    }

    /** Ends every open event, as when the stream stops. */
    @Synchronized
    fun end() {
        windows.keys.toList().forEach(::close)
        buffer.endSegment()
        dumpRequests.clear()
        kernelRanges.clear()
        persist()
    }

    /** Drops everything stored; an event that was open is gone and recording stops. */
    @Synchronized
    fun clear() {
        windows.clear()
        dumpRequests.clear()
        kernelRanges.clear()
        kernelSeen.clear()
        events = emptyList()
        linesDirty = false
        eventsDirty = false
        buffer.clear()
    }

    @Synchronized
    fun resize(capacityBytes: Long) {
        if (buffer.capacityBytes != capacityBytes) buffer.resize(capacityBytes)
    }

    /** The events with lines left, oldest first; an open one ends at the newest line. */
    @Synchronized
    fun events(): List<LogEvent> {
        settle()
        return events
    }

    /**
     * Writes new lines and changed events to the file; returns false when nothing was new. The moving
     * end of an open event is written with every [END_INTERVAL]th call only.
     */
    @Synchronized
    fun persist(): Boolean {
        if (!linesDirty && !eventsDirty) return false
        settle()
        buffer.flush()
        linesDirty = false
        lineWrites += 1
        if (eventsDirty || lineWrites >= END_INTERVAL) {
            buffer.saveEvents(events)
            events = buffer.events()
            eventsDirty = false
            lineWrites = 0
        }
        return true
    }

    private fun settle() {
        val end = buffer.lastPosition()
        if (end != null && windows.isNotEmpty()) {
            events = events.map { if (it.id in windows) it.copy(end = end) else it }
        }
    }

    private fun closeFinished(): Boolean {
        val finished = windows.filterValues { it.remaining <= 0 }.keys.toList()
        if (finished.isEmpty()) return false
        finished.forEach(::close)
        if (windows.isEmpty()) buffer.endSegment()
        return true
    }

    private fun close(id: Long) {
        val window = windows.remove(id) ?: return
        val end = buffer.lastPosition() ?: return
        kernelRanges += window.kernelFrom..(lookback.lastOrNull()?.time ?: window.kernelFrom)
        update(id) { it.copy(end = end, open = false) }
    }

    private fun addEvent(
        key: LogTriggerKey,
        start: LogPosition,
        end: LogPosition,
        nodes: List<LogNode>,
        open: Boolean,
    ): Long {
        settle()
        val id = (events.maxOfOrNull { it.id } ?: 0L) + 1
        val color = LogEventColors.next(events, start)
        events = events + LogEvent(id, key.reason, key.trigger, color, start, end, nodes.take(MAX_NODES), open)
        eventsDirty = true
        return id
    }

    private fun update(
        id: Long,
        change: (LogEvent) -> LogEvent,
    ) {
        events = events.map { if (it.id == id) change(it) else it }
        eventsDirty = true
    }

    private fun windowOf(key: LogTriggerKey): LogWindow = config.windowOf(key)

    private fun remember(record: LogRecord) {
        lookback.addLast(record)
        lookbackChars += record.text.length
        while (lookback.size > MAX_LOOKBACK_LINES || (lookbackChars > MAX_LOOKBACK_CHARS && lookback.size > 1)) {
            lookbackChars -= lookback.removeFirst().text.length
        }
    }

    /** The kernel lines of this boot that are stored; an earlier boot repeats the same text. */
    private fun seedKernelLines(bootTime: Long) {
        kernelSeen = buffer.blocks(LogSource.DMESG)
            .filter { it.lastTime >= bootTime - BOOT_TOLERANCE_MS }
            .flatMapTo(HashSet()) { block -> buffer.read(LogSource.DMESG, block.order).map { it.text } }
    }

    private companion object {
        /** The longest finite lookback, plus the triggering line. */
        const val MAX_LOOKBACK_LINES = LogWindow.MAX_BEFORE + 1
        const val MAX_LOOKBACK_CHARS = 8 * 1024 * 1024
        const val MAX_NODES = 200
        const val END_INTERVAL = 10
        const val BOOT_TOLERANCE_MS = 60_000L
    }
}
