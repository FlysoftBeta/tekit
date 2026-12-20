package app.tekit.primary.apps

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.util.Properties
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** The bytes read are not an APK this reader understands; a failing stream is a plain [IOException]. */
internal class MalformedApkException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * What one pass over an APK byte stream yields: the manifest identity, the first signer's
 * certificate as a lowercase hex MD5 of its DER encoding (null when the APK carries none), and the
 * MD5 and length of every byte read. Self-update can also request the Tekit product version.
 */
internal data class StreamedApk(
    val manifest: ApkManifest,
    val signature: String?,
    val md5: String,
    val size: Long,
    val productVersion: String? = null,
)

/**
 * Reads an APK from a stream in one forward pass, without a file.
 *
 * The local zip entries are walked in order: `AndroidManifest.xml` and the v1 signature blocks
 * (the `.RSA`, `.DSA` and `.EC` files directly in `META-INF`) are kept in memory. Self-update can
 * also read the product version asset. What follows the last local entry (the APK Signing Block,
 * the central directory and its end record) is
 * kept and parsed at the end. The signer comes from the v3 block, else the v2 block, else the v1
 * PKCS#7 block; it is read, not verified: PackageManager verifies the signature when it installs
 * the APK, and the daemon only installs the exact bytes whose MD5 this pass returns.
 *
 * Every byte read is also written to [sink] when one is given, so the same pass can feed an install.
 */
internal object ApkStream {
    /** The largest APK accepted from a stream. */
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024

    private const val LOCAL_HEADER = 0x04034b50
    private const val DATA_DESCRIPTOR = 0x08074b50
    private const val END_OF_CENTRAL_DIRECTORY = 0x06054b50
    private const val FLAG_DATA_DESCRIPTOR = 0x0008
    private const val METHOD_STORED = 0
    private const val METHOD_DEFLATED = 8
    private const val ZIP64_EXTRA = 0x0001
    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    private const val TEKIT_VERSION_ENTRY = "assets/tekit-version.properties"
    private const val MAX_TEKIT_VERSION_BYTES = 1024
    private const val MAX_SIGNATURE_FILE_BYTES = 1024 * 1024
    private const val MAX_TAIL_BYTES = 64 * 1024 * 1024
    private const val SIGNING_BLOCK_MAGIC = "APK Sig Block 42"
    private const val V2_BLOCK_ID = 0x7109871a
    private const val V3_BLOCK_ID = 0xf05368c0.toInt()

    fun read(
        input: InputStream,
        sink: OutputStream? = null,
        maxBytes: Long = MAX_APK_BYTES,
        readTekitVersion: Boolean = false,
    ): StreamedApk {
        val source = Source(input, sink, maxBytes)
        var manifest: ApkManifest? = null
        var tekitVersionProperties: ByteArray? = null
        val v1Blocks = mutableListOf<ByteArray>()
        var tailStart: Long
        while (true) {
            tailStart = source.position
            val signature = source.intOrEnd()
                ?: throw MalformedApkException("the stream ended before the zip central directory")
            if (signature != LOCAL_HEADER) {
                source.keep(signature)
                break
            }
            val entry = readLocalHeader(source)
            when {
                entry.name == ApkManifest.ENTRY -> {
                    val bytes = readEntry(source, entry, MAX_MANIFEST_BYTES)!!
                    manifest = try {
                        ApkManifest.parse(bytes)
                    } catch (failure: IOException) {
                        throw MalformedApkException("the manifest is malformed: ${failure.message}", failure)
                    }
                }
                isV1SignatureBlock(entry.name) ->
                    v1Blocks += readEntry(source, entry, MAX_SIGNATURE_FILE_BYTES)!!
                readTekitVersion && entry.name == TEKIT_VERSION_ENTRY -> {
                    if (tekitVersionProperties != null) {
                        throw MalformedApkException("the APK has more than one $TEKIT_VERSION_ENTRY")
                    }
                    tekitVersionProperties = readEntry(source, entry, MAX_TEKIT_VERSION_BYTES)!!
                }
                else -> readEntry(source, entry, null)
            }
        }
        val tail = source.drainTail(MAX_TAIL_BYTES)
        val found = manifest ?: throw MalformedApkException("the APK has no ${ApkManifest.ENTRY}")
        val signer = signingBlockSigner(tail, tailStart) ?: v1Signer(v1Blocks)
        return StreamedApk(
            manifest = found,
            signature = signer?.let { md5Hex(it) },
            md5 = source.md5(),
            size = source.position,
            productVersion = tekitVersionProperties?.let(::readProductVersion),
        )
    }

    private fun readProductVersion(bytes: ByteArray): String? {
        val properties = Properties()
        try {
            properties.load(bytes.inputStream())
        } catch (failure: IllegalArgumentException) {
            throw MalformedApkException("$TEKIT_VERSION_ENTRY is malformed", failure)
        }
        return properties.getProperty("productVersion")
    }

    private class LocalEntry(
        val name: String,
        val flags: Int,
        val method: Int,
        val compressedSize: Long,
        val size: Long,
    )

    private fun readLocalHeader(source: Source): LocalEntry {
        source.skip(2) // version needed
        val flags = source.u16()
        val method = source.u16()
        source.skip(8) // time, date, crc
        var compressedSize = source.u32()
        var size = source.u32()
        val nameLength = source.u16()
        val extraLength = source.u16()
        val name = String(source.bytes(nameLength), Charsets.UTF_8)
        val extra = source.bytes(extraLength)
        if (compressedSize == 0xffffffffL || size == 0xffffffffL) {
            val zip64 = zip64Sizes(extra) ?: throw MalformedApkException("$name has no zip64 sizes")
            size = zip64.first
            compressedSize = zip64.second
        }
        return LocalEntry(name, flags, method, compressedSize, size)
    }

    /** Reads one entry's data and its data descriptor; returns the content when [keepUpTo] is set. */
    private fun readEntry(source: Source, entry: LocalEntry, keepUpTo: Int?): ByteArray? {
        val describedLater = entry.flags and FLAG_DATA_DESCRIPTOR != 0
        val content = when (entry.method) {
            METHOD_STORED -> {
                if (describedLater) throw MalformedApkException("${entry.name} is stored with a data descriptor")
                if (keepUpTo != null) {
                    if (entry.size > keepUpTo) throw MalformedApkException("${entry.name} is too large")
                    source.bytes(entry.size.toInt())
                } else {
                    source.skip(entry.compressedSize)
                    null
                }
            }
            METHOD_DEFLATED ->
                if (describedLater || keepUpTo != null) {
                    inflate(source, entry, keepUpTo)
                } else {
                    source.skip(entry.compressedSize)
                    null
                }
            else -> throw MalformedApkException("${entry.name} uses compression method ${entry.method}")
        }
        if (describedLater) {
            val first = source.int()
            // The descriptor signature is optional; without it the first word is the CRC.
            source.skip(if (first == DATA_DESCRIPTOR) 12 else 8)
        }
        return content
    }

    private fun inflate(source: Source, entry: LocalEntry, keepUpTo: Int?): ByteArray? {
        val inflater = Inflater(true)
        val kept = if (keepUpTo != null) ByteArrayOutputStream() else null
        val input = ByteArray(16 * 1024)
        val output = ByteArray(64 * 1024)
        var supplied = 0
        try {
            while (!inflater.finished()) {
                if (inflater.needsInput()) {
                    supplied = source.read(input)
                    if (supplied < 0) throw MalformedApkException("${entry.name} ends inside its data")
                    inflater.setInput(input, 0, supplied)
                }
                val produced = try {
                    inflater.inflate(output)
                } catch (failure: DataFormatException) {
                    throw MalformedApkException("${entry.name} is not valid deflate data", failure)
                }
                if (kept != null) {
                    if (kept.size() + produced > keepUpTo!!) throw MalformedApkException("${entry.name} is too large")
                    kept.write(output, 0, produced)
                }
                if (produced == 0 && inflater.needsDictionary()) {
                    throw MalformedApkException("${entry.name} needs a preset dictionary")
                }
            }
            source.unread(input, supplied - inflater.remaining, inflater.remaining)
        } finally {
            inflater.end()
        }
        return kept?.toByteArray()
    }

    private fun zip64Sizes(extra: ByteArray): Pair<Long, Long>? {
        val buffer = ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.remaining() >= 4) {
            val id = buffer.short.toInt() and 0xffff
            val length = buffer.short.toInt() and 0xffff
            if (length > buffer.remaining()) return null
            if (id == ZIP64_EXTRA && length >= 16) return buffer.long to buffer.long
            buffer.position(buffer.position() + length)
        }
        return null
    }

    private fun isV1SignatureBlock(name: String): Boolean {
        if (!name.startsWith("META-INF/") || name.indexOf('/', 9) >= 0) return false
        val upper = name.uppercase()
        return upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC")
    }

    /**
     * The first certificate of the first signer of the v3, else v2, APK Signing Block in [tail],
     * which starts at [tailStart] of the APK. Null when the APK has no such block.
     */
    internal fun signingBlockSigner(tail: ByteArray, tailStart: Long): ByteArray? {
        val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        val end = endOfCentralDirectory(buffer) ?: throw MalformedApkException("the APK has no end of central directory")
        val centralDirectory = (buffer.getInt(end + 16).toLong() and 0xffffffffL) - tailStart
        if (centralDirectory < 0 || centralDirectory > end) {
            throw MalformedApkException("the central directory is outside the end of the APK")
        }
        val footer = centralDirectory.toInt() - 24
        if (footer < 0) return null
        val magic = String(tail, footer + 8, 16, Charsets.US_ASCII)
        if (magic != SIGNING_BLOCK_MAGIC) return null
        val blockSize = buffer.getLong(footer)
        val start = centralDirectory - blockSize - 8
        if (blockSize < 24 || start < 0 || buffer.getLong(start.toInt()) != blockSize) {
            throw MalformedApkException("the APK Signing Block is malformed")
        }
        val pairs = section(buffer, start.toInt() + 8, footer)
        var v2: ByteBuffer? = null
        var v3: ByteBuffer? = null
        while (pairs.remaining() >= 12) {
            val length = pairs.long
            if (length < 4 || length - 4 > pairs.remaining()) throw MalformedApkException("an APK Signing Block pair is malformed")
            val id = pairs.int
            val value = section(pairs, pairs.position(), pairs.position() + (length - 4).toInt())
            pairs.position(pairs.position() + (length - 4).toInt())
            when (id) {
                V2_BLOCK_ID -> v2 = value
                V3_BLOCK_ID -> v3 = value
            }
        }
        val block = v3 ?: v2 ?: return null
        return try {
            val signers = prefixed(block)
            val signer = prefixed(signers)
            val signedData = prefixed(signer)
            prefixed(signedData) // digests
            val certificates = prefixed(signedData)
            val certificate = prefixed(certificates)
            ByteArray(certificate.remaining()).also { certificate.get(it) }
        } catch (failure: RuntimeException) {
            throw MalformedApkException("the APK signer block is malformed", failure)
        }
    }

    private fun endOfCentralDirectory(buffer: ByteBuffer): Int? {
        val last = buffer.limit() - 22
        val first = maxOf(0, last - 0xffff)
        for (offset in last downTo first) {
            if (buffer.getInt(offset) == END_OF_CENTRAL_DIRECTORY &&
                offset + 22 + (buffer.getShort(offset + 20).toInt() and 0xffff) == buffer.limit()
            ) {
                return offset
            }
        }
        return null
    }

    private fun section(buffer: ByteBuffer, start: Int, end: Int): ByteBuffer {
        val copy = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        copy.limit(end)
        copy.position(start)
        return copy.slice().order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun prefixed(buffer: ByteBuffer): ByteBuffer {
        val length = buffer.int
        if (length < 0 || length > buffer.remaining()) throw MalformedApkException("a length prefix runs past its block")
        val value = section(buffer, buffer.position(), buffer.position() + length)
        buffer.position(buffer.position() + length)
        return value
    }

    private fun v1Signer(blocks: List<ByteArray>): ByteArray? {
        val factory = CertificateFactory.getInstance("X.509")
        for (block in blocks) {
            val certificate = try {
                factory.generateCertificates(ByteArrayInputStream(block)).firstOrNull()
            } catch (failure: CertificateException) {
                throw MalformedApkException("the v1 signature block is malformed", failure)
            }
            if (certificate != null) return certificate.encoded
        }
        return null
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).hexString()

    /** The stream with its position, MD5, optional copy and one unread buffer. */
    private class Source(
        private val input: InputStream,
        private val sink: OutputStream?,
        private val maxBytes: Long,
    ) {
        private val digest = MessageDigest.getInstance("MD5")
        private var pending = ByteArray(0)
        private var pendingOffset = 0
        private val kept = ByteArrayOutputStream()
        private val scratch = ByteArray(64 * 1024)

        /** The position of the next byte a caller reads. */
        var position = 0L
            private set

        /** Bytes read from [input] but not yet consumed by a caller. */
        private val pendingCount: Int get() = pending.size - pendingOffset

        fun read(buffer: ByteArray): Int {
            if (pendingCount > 0) {
                val count = minOf(pendingCount, buffer.size)
                System.arraycopy(pending, pendingOffset, buffer, 0, count)
                pendingOffset += count
                position += count
                return count
            }
            val read = input.read(buffer)
            if (read < 0) return -1
            consume(buffer, read)
            position += read
            return read
        }

        /** Gives back [count] bytes at [offset] of [buffer], the end of what [read] returned last. */
        fun unread(buffer: ByteArray, offset: Int, count: Int) {
            if (count == 0) return
            val rest = ByteArray(count + pendingCount)
            System.arraycopy(buffer, offset, rest, 0, count)
            System.arraycopy(pending, pendingOffset, rest, count, pendingCount)
            pending = rest
            pendingOffset = 0
            position -= count
        }

        private fun consume(buffer: ByteArray, count: Int) {
            if (position + pendingCount + count > maxBytes) throw MalformedApkException("the APK is larger than $maxBytes bytes")
            digest.update(buffer, 0, count)
            sink?.write(buffer, 0, count)
        }

        fun bytes(count: Int): ByteArray {
            val result = ByteArray(count)
            var filled = 0
            while (filled < count) {
                val chunk = ByteArray(minOf(count - filled, scratch.size))
                val read = read(chunk)
                if (read < 0) throw MalformedApkException("the stream ended inside the APK")
                System.arraycopy(chunk, 0, result, filled, read)
                filled += read
            }
            return result
        }

        fun skip(count: Long) {
            var left = count
            while (left > 0) {
                val chunk = if (left >= scratch.size) scratch else ByteArray(left.toInt())
                val read = read(chunk)
                if (read < 0) throw MalformedApkException("the stream ended inside the APK")
                left -= read
            }
        }

        fun u16(): Int {
            val bytes = bytes(2)
            return (bytes[0].toInt() and 0xff) or ((bytes[1].toInt() and 0xff) shl 8)
        }

        fun int(): Int = ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).int

        fun u32(): Long = int().toLong() and 0xffffffffL

        /** The next little-endian int, or null at a clean end of the stream. */
        fun intOrEnd(): Int? {
            val first = ByteArray(1)
            if (read(first) < 0) return null
            val rest = bytes(3)
            return ByteBuffer.wrap(byteArrayOf(first[0], rest[0], rest[1], rest[2]))
                .order(ByteOrder.LITTLE_ENDIAN).int
        }

        /** Starts the tail with an int that was already read. */
        fun keep(value: Int) {
            kept.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        }

        /** Reads everything that is left into the tail, which may hold at most [limit] bytes. */
        fun drainTail(limit: Int): ByteArray {
            while (true) {
                val read = read(scratch)
                if (read < 0) break
                if (kept.size() + read > limit) throw MalformedApkException("the APK central directory is too large")
                kept.write(scratch, 0, read)
            }
            return kept.toByteArray()
        }

        fun md5(): String = digest.digest().hexString()
    }
}

private fun ByteArray.hexString(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
