package app.tekit.logs

import java.nio.ByteBuffer
import java.util.zip.CRC32

/** Which system buffer a record comes from. */
enum class LogSource {
    LOGCAT,
    DMESG,
}

/**
 * One log line. [time] is wall-clock milliseconds; [approximate] marks a kernel time that could not
 * be aligned with the wall clock exactly.
 */
data class LogRecord(
    val time: Long,
    val level: LogLevel?,
    val text: String,
    val approximate: Boolean = false,
)

/** The fixed header in front of each block's payload. */
internal data class LogBlockHeader(
    val kind: Int,
    val flags: Int,
    /** The block's place in its source's timeline, or the generation of an event table. */
    val order: Long,
    val baseTime: Long,
    val firstTime: Long,
    val lastTime: Long,
    val count: Int,
    val payloadBytes: Int,
    val payloadCrc: Int,
) {
    fun encode(): ByteArray {
        val buffer = ByteBuffer.allocate(BYTES)
        buffer.putInt(MAGIC)
        buffer.put(kind.toByte()).put(flags.toByte()).putShort(0)
        buffer.putLong(order).putLong(baseTime).putLong(firstTime).putLong(lastTime)
        buffer.putInt(count).putInt(payloadBytes).putInt(payloadCrc)
        buffer.putInt(crc(buffer.array(), CRC_OFFSET))
        return buffer.array()
    }

    companion object {
        const val BYTES = 64
        private const val CRC_OFFSET = 52
        private const val MAGIC = 0x544B4C42

        /** The header in [bytes], or null for a free slot or a torn write. */
        fun decode(bytes: ByteArray): LogBlockHeader? {
            val buffer = ByteBuffer.wrap(bytes)
            if (buffer.getInt() != MAGIC) return null
            val kind = buffer.get().toInt()
            val flags = buffer.get().toInt()
            buffer.getShort()
            val header = LogBlockHeader(
                kind = kind,
                flags = flags,
                order = buffer.getLong(),
                baseTime = buffer.getLong(),
                firstTime = buffer.getLong(),
                lastTime = buffer.getLong(),
                count = buffer.getInt(),
                payloadBytes = buffer.getInt(),
                payloadCrc = buffer.getInt(),
            )
            if (buffer.getInt() != crc(bytes, CRC_OFFSET)) return null
            if (header.payloadBytes !in 0..LogBlockBuilder.CAPACITY || header.count < 0) return null
            return header
        }

        fun crc(
            bytes: ByteArray,
            length: Int = bytes.size,
        ): Int = CRC32().apply { update(bytes, 0, length) }.value.toInt()
    }
}

/**
 * Packs records into one block payload. A record is stored whole: one that does not fit is refused
 * and starts the next block, and one longer than a block is cut at a character boundary.
 */
internal class LogBlockBuilder(firstRecord: LogRecord) {
    val baseTime: Long = firstRecord.time
    var firstTime: Long = baseTime
        private set
    var lastTime: Long = baseTime
        private set
    var count = 0
        private set

    private val payload = ByteBuffer.allocate(CAPACITY)
    val payloadBytes: Int get() = payload.position()

    fun add(record: LogRecord): Boolean {
        val delta = record.time - baseTime
        if (delta !in Int.MIN_VALUE..Int.MAX_VALUE) return false
        val text = encodeText(record.text)
        if (payload.remaining() < RECORD_BYTES + text.size) return false
        payload.putInt(delta.toInt())
        val level = (record.level?.ordinal ?: -1) + 1
        payload.put((level or if (record.approximate) APPROXIMATE else 0).toByte())
        payload.putShort(text.size.toShort())
        payload.put(text)
        firstTime = minOf(firstTime, record.time)
        lastTime = maxOf(lastTime, record.time)
        count += 1
        return true
    }

    fun bytes(from: Int = 0): ByteArray = payload.array().copyOfRange(from, payload.position())

    fun header(
        kind: Int,
        flags: Int,
        order: Long,
    ) = LogBlockHeader(
        kind = kind,
        flags = flags,
        order = order,
        baseTime = baseTime,
        firstTime = firstTime,
        lastTime = lastTime,
        count = count,
        payloadBytes = payloadBytes,
        payloadCrc = LogBlockHeader.crc(payload.array(), payloadBytes),
    )

    companion object {
        const val BLOCK_BYTES = 16 * 1024
        const val CAPACITY = BLOCK_BYTES - LogBlockHeader.BYTES
        private const val RECORD_BYTES = 7
        private const val APPROXIMATE = 0x10
        private const val LEVEL_MASK = 0x0F

        private fun encodeText(text: String): ByteArray {
            val bytes = text.toByteArray(Charsets.UTF_8)
            var end = CAPACITY - RECORD_BYTES
            if (bytes.size <= end) return bytes
            while (bytes[end].toInt() and 0xC0 == 0x80) end--
            return bytes.copyOf(end)
        }

        /** The records of a payload, or null when it does not match its header. */
        fun decode(
            header: LogBlockHeader,
            payload: ByteArray,
        ): List<LogRecord>? {
            if (LogBlockHeader.crc(payload) != header.payloadCrc) return null
            val buffer = ByteBuffer.wrap(payload)
            return List(header.count) {
                val time = header.baseTime + buffer.getInt()
                val flags = buffer.get().toInt()
                val length = buffer.getShort().toInt()
                val text = String(payload, buffer.position(), length, Charsets.UTF_8)
                buffer.position(buffer.position() + length)
                LogRecord(
                    time = time,
                    level = LogLevel.entries.getOrNull((flags and LEVEL_MASK) - 1),
                    text = text,
                    approximate = flags and APPROXIMATE != 0,
                )
            }
        }
    }
}
