package app.tekit.logs

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** What one log export wrote. */
data class LogExportSummary(
    val directory: File,
    /** Events whose text was exported; an event with no lines left is skipped. */
    val events: Int,
    val bytes: Long,
) {
    companion object {
        const val INDEX_FILE = "index.txt"
    }
}

/**
 * Exports the stored log stream to a directory the user can reach.
 *
 * The stream is one timeline of logcat and kernel lines shared by events, so an export writes that
 * timeline once (`timeline.txt`) and one text per event (`events/<id>.txt`) under the caller's
 * filter. An event with no lines left is skipped instead of creating an empty file.
 */
internal object LogExporter {
    const val TIMELINE_FILE = "timeline.txt"
    const val EVENTS_DIRECTORY = "events"

    fun export(
        view: LogView,
        lines: LogLines,
        format: LogFormat,
        destination: File,
    ): LogExportSummary {
        if (!destination.isDirectory && !destination.mkdirs()) {
            throw IOException("could not create ${destination.path}")
        }
        val eventsDirectory = File(destination, EVENTS_DIRECTORY)
        if (!eventsDirectory.isDirectory && !eventsDirectory.mkdirs()) {
            throw IOException("could not create ${eventsDirectory.path}")
        }
        var bytes = write(destination, TIMELINE_FILE, render(view, view.rowsBetween(0, view.length), lines, format))
        val index = StringBuilder("# tekit logs\n")
        var exported = 0
        for (entry in view.events.sortedBy { it.event.start }) {
            val text = render(view, view.rowsBetween(entry.start, entry.end), lines, format)
            if (text.isEmpty()) continue
            val name = "${entry.event.id}.txt"
            bytes += write(eventsDirectory, name, text)
            exported++
            val event = entry.event
            index.append("${event.id}\t${event.reason}\t${event.start.block}\t${event.trigger ?: "-"}\t$name\n")
        }
        bytes += write(destination, LogExportSummary.INDEX_FILE, index.toString().toByteArray(Charsets.UTF_8))
        return LogExportSummary(destination, exported, bytes)
    }

    private fun write(directory: File, name: String, content: ByteArray): Long {
        val file = File(directory, name)
        file.writeBytes(content)
        return file.length()
    }

    /**
     * Renders the rows of [range]. Rows whose line is no longer in the buffer are skipped; a gap row
     * keeps its marker so the text still shows where the stream was cut.
     */
    private fun render(
        view: LogView,
        range: IntRange,
        lines: LogLines,
        format: LogFormat,
    ): ByteArray {
        if (range.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        for (index in range) {
            val row = view.row(index)
            val text = if (row.gap) GAP_LINE else lines.load(row)?.let { format.line(row.source, it) } ?: continue
            out.write(text.toByteArray(Charsets.UTF_8))
            out.write('\n'.code)
        }
        return out.toByteArray()
    }

    /** The marker the log page shows where the buffer no longer holds the lines in between. */
    private const val GAP_LINE = "--------- gap"
}
