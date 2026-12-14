package app.tekit.logs

import java.io.ByteArrayOutputStream

/**
 * A range of rows as one UTF-8 text with random access, rendered from the buffer on every read.
 *
 * Only the byte length of each chunk of rows is kept. When lines are dropped from the buffer while
 * the document is open, their chunk is padded with spaces so that later offsets stay valid.
 */
class LogDocument(
    private val view: LogView,
    private val rows: IntRange,
    private val lines: LogLines,
) {
    private val format = LogFormat()
    private val offsets: LongArray
    private var cachedChunk = -1
    private var cached = ByteArray(0)

    init {
        val count = if (rows.isEmpty()) 0 else rows.last - rows.first + 1
        val chunks = (count + CHUNK_ROWS - 1) / CHUNK_ROWS
        offsets = LongArray(chunks + 1)
        for (chunk in 0 until chunks) offsets[chunk + 1] = offsets[chunk] + render(chunk).size
    }

    val size: Long get() = offsets.last()

    /** Copies up to [length] bytes from [offset] into [target]; returns 0 at the end. */
    @Synchronized
    fun read(
        offset: Long,
        length: Int,
        target: ByteArray,
    ): Int {
        var copied = 0
        while (copied < length && offset + copied < size) {
            val position = offset + copied
            val chunk = offsets.indexOfLast { it <= position }
            val bytes = chunk(chunk)
            val from = (position - offsets[chunk]).toInt()
            val part = minOf(bytes.size - from, length - copied)
            bytes.copyInto(target, copied, from, from + part)
            copied += part
        }
        return copied
    }

    private fun chunk(index: Int): ByteArray {
        if (index != cachedChunk) {
            val expected = (offsets[index + 1] - offsets[index]).toInt()
            val rendered = render(index)
            cached = rendered.copyOf(expected)
            if (rendered.size < expected) cached.fill(' '.code.toByte(), rendered.size)
            cachedChunk = index
        }
        return cached
    }

    private fun render(chunk: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val first = rows.first + chunk * CHUNK_ROWS
        for (index in first..minOf(first + CHUNK_ROWS - 1, rows.last)) {
            val row = view.row(index)
            val text = if (row.gap) GAP_LINE else lines.load(row)?.let { format.line(row.source, it) } ?: continue
            out.write(text.toByteArray(Charsets.UTF_8))
            out.write('\n'.code)
        }
        return out.toByteArray()
    }

    private companion object {
        const val CHUNK_ROWS = 256
        const val GAP_LINE = "--------- gap"
    }
}
