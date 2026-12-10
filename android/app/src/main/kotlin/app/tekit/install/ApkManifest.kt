package app.tekit.install

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/** The `<manifest>` attributes that tell a base APK from a split. */
internal data class ApkIdentity(val packageName: String, val split: String?)

/**
 * Reads the root element of a compiled (binary XML) `AndroidManifest.xml`. PackageManager only
 * parses base APKs before install, so splits are identified here.
 */
internal object ApkManifest {
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val UTF8_FLAG = 0x100
    private const val TYPE_STRING = 0x03

    /** Null when [apk] is not a readable APK. */
    fun read(apk: File): ApkIdentity? = try {
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: return null
            parse(zip.getInputStream(entry).use { it.readBytes() })
        }
    } catch (failure: java.io.IOException) {
        null
    }

    fun parse(xml: ByteArray): ApkIdentity? = try {
        parseOrThrow(ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN))
    } catch (failure: IndexOutOfBoundsException) {
        null
    } catch (failure: IllegalArgumentException) {
        null
    }

    private fun parseOrThrow(buffer: ByteBuffer): ApkIdentity? {
        var strings: List<String?> = emptyList()
        var offset = buffer.getShort(2).toInt() and 0xffff
        while (offset + 8 <= buffer.limit()) {
            val type = buffer.getShort(offset).toInt() and 0xffff
            val size = buffer.getInt(offset + 4)
            if (size <= 0) return null
            when (type) {
                RES_STRING_POOL_TYPE -> strings = stringPool(buffer, offset)
                RES_XML_START_ELEMENT_TYPE -> return manifestAttributes(buffer, offset, strings)
            }
            offset += size
        }
        return null
    }

    private fun manifestAttributes(buffer: ByteBuffer, chunk: Int, strings: List<String?>): ApkIdentity? {
        val headerSize = buffer.getShort(chunk + 2).toInt() and 0xffff
        val ext = chunk + headerSize
        val name = strings.getOrNull(buffer.getInt(ext + 4))
        if (name != "manifest") return null
        val attributeStart = buffer.getShort(ext + 8).toInt() and 0xffff
        val attributeSize = buffer.getShort(ext + 10).toInt() and 0xffff
        val attributeCount = buffer.getShort(ext + 12).toInt() and 0xffff
        var packageName: String? = null
        var split: String? = null
        for (index in 0 until attributeCount) {
            val attribute = ext + attributeStart + index * attributeSize
            val namespace = buffer.getInt(attribute)
            // `package` and `split` carry no namespace; android:* attributes are not needed here.
            if (namespace != -1) continue
            val value = attributeString(buffer, attribute, strings) ?: continue
            when (strings.getOrNull(buffer.getInt(attribute + 4))) {
                "package" -> packageName = value
                "split" -> split = value
            }
        }
        return packageName?.takeIf { it.isNotBlank() }?.let { ApkIdentity(it, split?.takeIf(String::isNotBlank)) }
    }

    private fun attributeString(buffer: ByteBuffer, attribute: Int, strings: List<String?>): String? {
        val raw = buffer.getInt(attribute + 8)
        if (raw >= 0) return strings.getOrNull(raw)
        val dataType = buffer.get(attribute + 15).toInt() and 0xff
        return if (dataType == TYPE_STRING) strings.getOrNull(buffer.getInt(attribute + 16)) else null
    }

    private fun stringPool(buffer: ByteBuffer, chunk: Int): List<String?> {
        val count = buffer.getInt(chunk + 8)
        val flags = buffer.getInt(chunk + 16)
        val stringsStart = chunk + buffer.getInt(chunk + 20)
        val utf8 = flags and UTF8_FLAG != 0
        val headerSize = buffer.getShort(chunk + 2).toInt() and 0xffff
        return List(count) { index ->
            val start = stringsStart + buffer.getInt(chunk + headerSize + index * 4)
            if (utf8) utf8String(buffer, start) else utf16String(buffer, start)
        }
    }

    private fun utf8String(buffer: ByteBuffer, start: Int): String {
        var position = start + lengthBytes8(buffer, start)
        val length = length8(buffer, position)
        position += lengthBytes8(buffer, position)
        val bytes = ByteArray(length) { buffer.get(position + it) }
        return String(bytes, Charsets.UTF_8)
    }

    private fun utf16String(buffer: ByteBuffer, start: Int): String {
        val first = buffer.getShort(start).toInt() and 0xffff
        val (length, skip) = if (first and 0x8000 != 0) {
            ((first and 0x7fff) shl 16 or (buffer.getShort(start + 2).toInt() and 0xffff)) to 4
        } else {
            first to 2
        }
        val chars = CharArray(length) { buffer.getChar(start + skip + it * 2) }
        return String(chars)
    }

    private fun length8(buffer: ByteBuffer, position: Int): Int {
        val first = buffer.get(position).toInt() and 0xff
        return if (first and 0x80 != 0) {
            (first and 0x7f) shl 8 or (buffer.get(position + 1).toInt() and 0xff)
        } else {
            first
        }
    }

    private fun lengthBytes8(buffer: ByteBuffer, position: Int): Int =
        if (buffer.get(position).toInt() and 0x80 != 0) 2 else 1
}
