package app.tekit.logs

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.math.abs

/**
 * Turns `logcat -v threadtime` lines into records. The format has no year, so a time that would lie
 * more than a day ahead belongs to the previous one. One parser serves one stream.
 */
internal class LogcatParser(
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private var minuteText = ""
    private var minuteTime = 0L
    private var lastTime: Long? = null

    /**
     * The record of [line], or null for a buffer header, for a line of logd's copy of the kernel
     * buffer, which is read from dmesg instead, and for text before the first dated line.
     */
    fun parse(line: String): LogRecord? {
        if (line.startsWith(HEADER_PREFIX)) return null
        val match = THREADTIME.find(line)
            ?: return lastTime?.let { LogRecord(it, null, line) }
        val (minute, second, millis, pid, tid, letter) = match.destructured
        if (pid == "0" && tid == "0") return null
        if (minute != minuteText) {
            minuteTime = minuteStart(minute) ?: return lastTime?.let { LogRecord(it, null, line) }
            minuteText = minute
        }
        val time = minuteTime + second.toInt() * 1_000L + millis.toInt()
        lastTime = time
        return LogRecord(time, LogLevel.ofLetter(letter.single()), line)
    }

    private fun minuteStart(text: String): Long? {
        val current = now()
        val zone = zone()
        val year = Instant.ofEpochMilli(current).atZone(zone).year
        for (candidate in listOf(year, year - 1)) {
            val time = try {
                LocalDateTime.parse("$candidate-$text", MINUTE).atZone(zone).toInstant().toEpochMilli()
            } catch (failure: DateTimeParseException) {
                continue
            }
            if (time <= current + DAY_MS) return time
        }
        return null
    }

    private companion object {
        const val HEADER_PREFIX = "--------- "
        const val DAY_MS = 86_400_000L
        val THREADTIME = Regex("""^(\d\d-\d\d \d\d:\d\d):(\d\d)\.(\d{3})\s+(\d+)\s+(\d+) ([VDIWEF]) """)
        val MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
    }
}

/** One `dmesg -r` line; [uptimeMillis] is the kernel's own timestamp. */
internal data class KernelLine(
    val uptimeMillis: Long,
    val level: LogLevel?,
    val text: String,
)

internal object KernelLines {
    private val RAW = Regex("""^<(\d+)>(\[\s*(\d+)\.(\d{3})\d*\].*)$""")

    /** The lines of a `dmesg -r` snapshot; an unstamped line belongs to the one before it. */
    fun parse(lines: Sequence<String>): List<KernelLine> {
        val result = ArrayList<KernelLine>()
        for (line in lines) {
            val match = RAW.find(line)
            if (match == null) {
                val previous = result.lastOrNull() ?: continue
                if (line.isNotBlank()) result += previous.copy(text = line)
                continue
            }
            val (priority, text, seconds, millis) = match.destructured
            result += KernelLine(seconds.toLong() * 1_000 + millis.toLong(), level(priority), text)
        }
        return result
    }

    /** The lower three bits are the syslog severity; the rest is the facility. */
    private fun level(priority: String): LogLevel? =
        when ((priority.toIntOrNull() ?: return null) and 7) {
            0, 1, 2 -> LogLevel.FATAL
            3 -> LogLevel.ERROR
            4 -> LogLevel.WARN
            5, 6 -> LogLevel.INFO
            else -> LogLevel.DEBUG
        }
}

/**
 * Converts kernel timestamps of the current boot to wall-clock time.
 *
 * The kernel clock equals `SystemClock.uptimeMillis` and stands still in deep sleep, so its offset
 * to the wall clock grows with every sleep. [sample] records the offset while capture runs, and the
 * kernel's own `suspend entry/exit` lines, which print UTC time, give it for the time before. A
 * line takes the offset of the nearest known point and is approximate when the points around it
 * disagree.
 */
internal class KernelClock {
    private class Point(
        val uptime: Long,
        val offset: Long,
    )

    private val samples = ArrayList<Point>()
    private var sleptBeforeFirstSample = false

    /** [elapsed] is `SystemClock.elapsedRealtime`, which keeps counting in deep sleep. */
    @Synchronized
    fun sample(
        uptime: Long,
        elapsed: Long,
        wall: Long,
    ) {
        if (samples.isEmpty()) sleptBeforeFirstSample = elapsed - uptime > TOLERANCE_MS
        val point = Point(uptime, wall - uptime)
        // A stretch of equal offsets needs only its two ends.
        if (samples.size >= 2 && samples.takeLast(2).all { abs(it.offset - point.offset) <= DRIFT_MS }) {
            samples.removeAt(samples.lastIndex)
        }
        samples += point
        if (samples.size > MAX_SAMPLES) samples.removeAt(0)
    }

    @Synchronized
    fun convert(lines: List<KernelLine>): List<LogRecord> {
        val marks = lines.mapNotNull(::mark)
        val points = (samples + marks).sortedBy { it.uptime }
        if (points.isEmpty()) return emptyList()
        var next = 0
        return lines.map { line ->
            while (next < points.size && points[next].uptime < line.uptimeMillis) next++
            // Unstamped order is not guaranteed, so step back when a line is older than its predecessor.
            while (next > 0 && points[next - 1].uptime >= line.uptimeMillis) next--
            val before = points.getOrNull(next - 1)
            val after = points.getOrNull(next)
            val nearest = when {
                before == null -> after!!
                after == null -> before
                line.uptimeMillis - before.uptime <= after.uptime - line.uptimeMillis -> before
                else -> after
            }
            val approximate = when {
                before != null && after != null -> abs(before.offset - after.offset) > TOLERANCE_MS
                before == null -> sleptBeforeFirstSample && after === samples.firstOrNull()
                else -> false
            }
            LogRecord(line.uptimeMillis + nearest.offset, line.level, line.text, approximate)
        }
    }

    private fun mark(line: KernelLine): Point? {
        val match = SUSPEND.find(line.text) ?: return null
        val wall = try {
            LocalDateTime.parse(match.groupValues[1], UTC_TIME).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (failure: DateTimeParseException) {
            return null
        }
        val millis = match.groupValues[2].padEnd(3, '0').take(3).toLong()
        return Point(line.uptimeMillis, wall + millis - line.uptimeMillis)
    }

    private companion object {
        const val TOLERANCE_MS = 1_000L
        const val DRIFT_MS = 20L
        const val MAX_SAMPLES = 2_000
        val SUSPEND = Regex("""suspend (?:entry|exit) (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)(?:\.(\d+))? UTC""")
        val UTC_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
    }
}
