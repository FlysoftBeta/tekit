package app.tekit.primary.update

import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Reads a release package that may be split into volumes (`*.tar.zst.00`, `.01`, ...).
 *
 * [first] is the file the user picked; it must be the first volume. The stream follows the zstd
 * frame layout of the bytes it returns: when the current file ends between frames the package is
 * complete and the stream ends; when it ends inside a frame [nextVolume] is asked for volume 2, 3,
 * ... and must return the file the user picked for that volume. No other file is read.
 */
internal class VolumeInputStream(
    private val first: File,
    private val split: Boolean,
    private val nextVolume: (number: Int) -> File,
) : InputStream() {
    private var number = 1
    private var current: InputStream = first.inputStream()
    private val frames = ZstdFrameTracker()

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            val read = current.read(buffer, offset, length)
            if (read >= 0) {
                frames.consume(buffer, offset, read)
                return read
            }
            if (frames.atFrameBoundary) return -1
            if (!split) {
                throw IOException("${first.name} ends inside a zstd frame")
            }
            val wanted = number + 1
            val next = nextVolume(wanted)
            if (UpdatePackage.volumeIndex(next.name) != wanted - 1) {
                throw IOException("volume $wanted was expected, got ${next.name}")
            }
            val stream = next.inputStream()
            current.close()
            current = stream
            number = wanted
        }
    }

    override fun close() {
        current.close()
    }
}

/**
 * Walks the zstd frame format (RFC 8878) over raw compressed bytes without decoding them, so a
 * reader can tell whether its input ended between frames.
 */
internal class ZstdFrameTracker {
    private enum class Part { MAGIC, SKIPPABLE_SIZE, DESCRIPTOR, HEADER, BLOCK_HEADER, CONTENT, CHECKSUM }

    private var part = Part.MAGIC
    private val field = ByteArray(8)
    private var fieldLength = 4
    private var fieldRead = 0
    private var remaining = 0L
    private var skippable = false
    private var lastBlock = false
    private var checksum = false

    val atFrameBoundary: Boolean
        get() = part == Part.MAGIC && fieldRead == 0

    fun consume(buffer: ByteArray, offset: Int, length: Int) {
        var index = offset
        val end = offset + length
        while (index < end) {
            if (part == Part.CONTENT) {
                val skipped = minOf(remaining, (end - index).toLong()).toInt()
                index += skipped
                remaining -= skipped
                if (remaining == 0L) afterContent()
                continue
            }
            field[fieldRead++] = buffer[index++]
            if (fieldRead == fieldLength) {
                fieldRead = 0
                onField()
            }
        }
    }

    private fun onField() {
        when (part) {
            Part.MAGIC -> {
                val magic = littleEndian(4)
                when {
                    magic == FRAME_MAGIC -> expect(Part.DESCRIPTOR, 1)
                    magic and SKIPPABLE_MASK == SKIPPABLE_MAGIC -> expect(Part.SKIPPABLE_SIZE, 4)
                    else -> throw IOException("不是 zstd 数据")
                }
            }
            Part.SKIPPABLE_SIZE -> {
                skippable = true
                content(littleEndian(4))
            }
            Part.DESCRIPTOR -> {
                val descriptor = field[0].toInt() and 0xff
                val singleSegment = descriptor and 0x20 != 0
                checksum = descriptor and 0x04 != 0
                val sizeFlag = descriptor ushr 6
                val dictionaryBytes = intArrayOf(0, 1, 2, 4)[descriptor and 0x03]
                val sizeBytes = if (sizeFlag == 0) (if (singleSegment) 1 else 0) else 1 shl sizeFlag
                val windowBytes = if (singleSegment) 0 else 1
                val header = windowBytes + dictionaryBytes + sizeBytes
                if (header == 0) expect(Part.BLOCK_HEADER, 3) else expect(Part.HEADER, header)
            }
            Part.HEADER -> expect(Part.BLOCK_HEADER, 3)
            Part.BLOCK_HEADER -> {
                val header = littleEndian(3)
                lastBlock = header and 1L != 0L
                val size = header ushr 3
                when ((header ushr 1 and 3L).toInt()) {
                    0, 2 -> content(size)
                    1 -> content(1)
                    else -> throw IOException("zstd 块类型无效")
                }
            }
            Part.CHECKSUM -> expect(Part.MAGIC, 4)
            Part.CONTENT -> error("content is skipped, not read as a field")
        }
    }

    private fun content(size: Long) {
        part = Part.CONTENT
        remaining = size
        if (size == 0L) afterContent()
    }

    private fun afterContent() {
        when {
            skippable -> {
                skippable = false
                expect(Part.MAGIC, 4)
            }
            !lastBlock -> expect(Part.BLOCK_HEADER, 3)
            checksum -> expect(Part.CHECKSUM, 4)
            else -> expect(Part.MAGIC, 4)
        }
    }

    private fun expect(next: Part, length: Int) {
        part = next
        fieldLength = length
    }

    private fun littleEndian(length: Int): Long {
        var value = 0L
        for (index in length - 1 downTo 0) value = value shl 8 or (field[index].toLong() and 0xff)
        return value
    }

    private companion object {
        const val FRAME_MAGIC = 0xFD2FB528L
        const val SKIPPABLE_MAGIC = 0x184D2A50L
        const val SKIPPABLE_MASK = 0xFFFFFFF0L
    }
}
