package app.tekit.primary.apps

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * The identity an APK declares on its `<manifest>` element.
 *
 * `PackageManager.getPackageArchiveInfo` refuses a split APK, so a split is identified by reading the
 * binary manifest directly. [split] is null for a base APK. [versionCode] combines
 * `versionCodeMajor` and `versionCode`; [versionName] is null when the manifest has none or names it
 * through a resource reference.
 */
internal data class ApkManifest(
    val packageName: String,
    val split: String?,
    val versionCode: Long? = null,
    val versionName: String? = null,
) {
    companion object {
        const val ENTRY = "AndroidManifest.xml"

        fun read(apk: File): ApkManifest =
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry(ENTRY) ?: throw IOException("${apk.name} has no $ENTRY")
                parse(zip.getInputStream(entry).use { it.readBytes() })
            }

        /** Parses a compiled manifest; any malformed structure is an [IOException]. */
        fun parse(bytes: ByteArray): ApkManifest =
            try {
                parseChunks(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
            } catch (failure: RuntimeException) {
                throw IOException("the binary manifest is malformed", failure)
            }

        private fun parseChunks(buffer: ByteBuffer): ApkManifest {
            if (buffer.u16(0) != TYPE_XML) throw IOException("the manifest is not binary XML")
            var strings: ManifestStrings? = null
            var offset = buffer.u16(2)
            while (offset < buffer.limit()) {
                val size = buffer.getInt(offset + 4)
                if (size < CHUNK_HEADER) throw IOException("the manifest has a chunk of $size bytes")
                when (buffer.u16(offset)) {
                    TYPE_STRING_POOL -> strings = ManifestStrings(buffer, offset)
                    TYPE_START_ELEMENT -> {
                        // The root element is the only one that carries the identity.
                        val pool = strings ?: throw IOException("the manifest has no string pool")
                        return rootIdentity(buffer, offset, pool)
                    }
                }
                offset += size
            }
            throw IOException("the manifest has no root element")
        }

        private fun rootIdentity(
            buffer: ByteBuffer,
            chunk: Int,
            strings: ManifestStrings,
        ): ApkManifest {
            val element = chunk + buffer.u16(chunk + 2)
            val name = strings[buffer.getInt(element + 4)]
            if (name != "manifest") throw IOException("the manifest root is <$name>")
            val first = element + buffer.u16(element + 8)
            val stride = buffer.u16(element + 10)
            var packageName: String? = null
            var split: String? = null
            var versionCode: Int? = null
            var versionCodeMajor: Int? = null
            var versionName: String? = null
            repeat(buffer.u16(element + 12)) { index ->
                val attribute = first + index * stride
                val raw = buffer.getInt(attribute + 8)
                val type = buffer.u8(attribute + 15)
                val data = buffer.getInt(attribute + 16)
                val text = when {
                    raw >= 0 -> strings[raw]
                    type == TYPE_STRING -> strings[data]
                    else -> null
                }
                val integer = if (type == TYPE_INT_DEC || type == TYPE_INT_HEX) data else null
                when (strings[buffer.getInt(attribute + 4)]) {
                    "package" -> packageName = text
                    "split" -> split = text
                    "versionCode" -> versionCode = integer ?: text?.toIntOrNull()
                    "versionCodeMajor" -> versionCodeMajor = integer ?: text?.toIntOrNull()
                    "versionName" -> versionName = text
                }
            }
            return ApkManifest(
                packageName = packageName?.takeIf { it.isNotBlank() }
                    ?: throw IOException("the manifest has no package name"),
                split = split?.takeIf { it.isNotBlank() },
                versionCode = versionCode?.let { code ->
                    ((versionCodeMajor ?: 0).toLong() shl 32) or (code.toLong() and 0xffffffffL)
                },
                versionName = versionName?.takeIf { it.isNotBlank() },
            )
        }

        private const val TYPE_STRING = 0x03
        private const val TYPE_INT_DEC = 0x10
        private const val TYPE_INT_HEX = 0x11
        private const val TYPE_STRING_POOL = 0x0001
        private const val TYPE_XML = 0x0003
        private const val TYPE_START_ELEMENT = 0x0102
        private const val CHUNK_HEADER = 8
    }
}

/** The string pool chunk at [chunk]; aapt writes it in UTF-8 or in UTF-16. */
private class ManifestStrings(private val buffer: ByteBuffer, chunk: Int) {
    private val offsets = chunk + buffer.u16(chunk + 2)
    private val count = buffer.getInt(chunk + 8)
    private val utf8 = (buffer.getInt(chunk + 16) and UTF8_FLAG) != 0
    private val data = chunk + buffer.getInt(chunk + 20)

    operator fun get(index: Int): String {
        if (index !in 0 until count) throw IOException("string $index is outside the pool")
        val start = data + buffer.getInt(offsets + index * 4)
        return if (utf8) utf8At(start) else utf16At(start)
    }

    private fun utf8At(start: Int): String {
        // The UTF-16 length comes first and is not needed.
        var position = start + if ((buffer.u8(start) and 0x80) != 0) 2 else 1
        var length = buffer.u8(position++)
        if ((length and 0x80) != 0) {
            length = ((length and 0x7f) shl 8) or buffer.u8(position++)
        }
        return String(bytes(position, length), Charsets.UTF_8)
    }

    private fun utf16At(start: Int): String {
        var position = start
        var length = buffer.u16(position)
        position += 2
        if ((length and 0x8000) != 0) {
            length = ((length and 0x7fff) shl 16) or buffer.u16(position)
            position += 2
        }
        return String(bytes(position, length * 2), Charsets.UTF_16LE)
    }

    private fun bytes(position: Int, length: Int): ByteArray {
        if (length < 0 || length > buffer.limit() - position) {
            throw IOException("a string ends outside the manifest")
        }
        return ByteArray(length) { buffer.get(position + it) }
    }

    private companion object {
        const val UTF8_FLAG = 0x100
    }
}

private fun ByteBuffer.u8(offset: Int): Int = get(offset).toInt() and 0xff

private fun ByteBuffer.u16(offset: Int): Int = getShort(offset).toInt() and 0xffff
