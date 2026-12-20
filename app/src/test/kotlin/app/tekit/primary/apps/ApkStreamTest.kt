package app.tekit.primary.apps

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkStreamTest {
    @Test
    fun readsTheManifestSignerAndDigestInOnePass() {
        val apk = withSigningBlock(zip(deflatedManifest = true), CERTIFICATE)
        val sink = ByteArrayOutputStream()

        val read = ApkStream.read(ByteArrayInputStream(apk), sink)

        assertEquals("com.example.app", read.manifest.packageName)
        assertNull(read.manifest.split)
        assertEquals(0x1_0000_0007L, read.manifest.versionCode)
        assertEquals("7.0", read.manifest.versionName)
        assertEquals(md5(CERTIFICATE), read.signature)
        assertEquals(md5(apk), read.md5)
        assertEquals(apk.size.toLong(), read.size)
        assertArrayEquals(apk, sink.toByteArray())
    }

    @Test
    fun readsAStoredManifest() {
        val apk = withSigningBlock(zip(deflatedManifest = false), CERTIFICATE)

        val read = ApkStream.read(ByteArrayInputStream(apk))

        assertEquals("com.example.app", read.manifest.packageName)
        assertEquals(md5(CERTIFICATE), read.signature)
    }

    @Test
    fun reportsNoSignerForAnUnsignedApk() {
        val apk = zip(deflatedManifest = true)

        assertNull(ApkStream.read(ByteArrayInputStream(apk)).signature)
    }

    @Test
    fun readsTheProductVersionAssetOnlyWhenRequested() {
        val apk = zip(deflatedManifest = true, versionProperties = "productVersion=3.0.0\n".toByteArray())

        assertEquals("3.0.0", ApkStream.read(apk.inputStream(), readTekitVersion = true).productVersion)
        assertNull(ApkStream.read(apk.inputStream()).productVersion)
    }

    @Test
    fun limitsTheSizeOfTheProductVersionAsset() {
        val apk = zip(deflatedManifest = true, versionProperties = ByteArray(2048))

        assertThrows(MalformedApkException::class.java) {
            ApkStream.read(apk.inputStream(), readTekitVersion = true)
        }
        assertNull(ApkStream.read(apk.inputStream()).productVersion)
    }

    @Test
    fun returnsNoProductVersionWhenTheAssetIsMissing() {
        val apk = zip(deflatedManifest = false)

        assertNull(ApkStream.read(apk.inputStream(), readTekitVersion = true).productVersion)
    }

    @Test
    fun readsInOddChunks() {
        val apk = withSigningBlock(zip(deflatedManifest = true), CERTIFICATE)
        val trickle = object : java.io.InputStream() {
            private var position = 0
            override fun read(): Int = if (position < apk.size) apk[position++].toInt() and 0xff else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= apk.size) return -1
                val count = minOf(length, 7, apk.size - position)
                System.arraycopy(apk, position, buffer, offset, count)
                position += count
                return count
            }
        }

        val read = ApkStream.read(trickle)

        assertEquals(md5(CERTIFICATE), read.signature)
        assertEquals(md5(apk), read.md5)
    }

    @Test
    fun rejectsATruncatedApk() {
        val apk = withSigningBlock(zip(deflatedManifest = true), CERTIFICATE)

        assertThrows(IOException::class.java) {
            ApkStream.read(ByteArrayInputStream(apk.copyOf(apk.size / 2)))
        }
    }

    @Test
    fun rejectsAnApkLargerThanTheLimit() {
        val apk = zip(deflatedManifest = true)

        assertThrows(IOException::class.java) {
            ApkStream.read(ByteArrayInputStream(apk), maxBytes = apk.size - 1L)
        }
    }

    @Test
    fun rejectsAZipWithoutAManifest() {
        val bytes = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex"))
                zip.write(ByteArray(100))
                zip.closeEntry()
            }
        }.toByteArray()

        assertThrows(IOException::class.java) { ApkStream.read(ByteArrayInputStream(bytes)) }
    }

    /** A zip with a manifest, a deflated entry with a data descriptor and a stored entry. */
    private fun zip(deflatedManifest: Boolean, versionProperties: ByteArray? = null): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(ByteArray(200_000) { (it % 251).toByte() })
            zip.closeEntry()
            val manifest = manifest()
            zip.putNextEntry(
                ZipEntry(ApkManifest.ENTRY).apply {
                    if (!deflatedManifest) stored(manifest)
                },
            )
            zip.write(manifest)
            zip.closeEntry()
            if (versionProperties != null) {
                zip.putNextEntry(ZipEntry("assets/tekit-version.properties"))
                zip.write(versionProperties)
                zip.closeEntry()
            }
            val library = ByteArray(70_000) { (it * 7).toByte() }
            zip.putNextEntry(ZipEntry("lib/arm64-v8a/libexample.so").apply { stored(library) })
            zip.write(library)
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun ZipEntry.stored(content: ByteArray) {
        method = ZipEntry.STORED
        size = content.size.toLong()
        compressedSize = content.size.toLong()
        crc = CRC32().apply { update(content) }.value
    }

    /** Inserts a v2 APK Signing Block with one signer and [certificate] before the central directory. */
    private fun withSigningBlock(zip: ByteArray, certificate: ByteArray): ByteArray {
        val buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        val end = zip.size - 22
        val centralDirectory = buffer.getInt(end + 16)
        val certificates = prefixed(prefixed(certificate))
        val signedData = prefixed(prefixed(ByteArray(0)) + certificates)
        val signer = prefixed(signedData + prefixed(ByteArray(0)) + prefixed(ByteArray(0)))
        val value = prefixed(signer)
        val pair = ByteBuffer.allocate(12 + value.size).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(4L + value.size).putInt(0x7109871a).put(value).array()
        val blockSize = pair.size + 24L
        val block = ByteBuffer.allocate(pair.size + 32).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(blockSize).put(pair).putLong(blockSize).put("APK Sig Block 42".toByteArray()).array()
        val result = zip.copyOfRange(0, centralDirectory) + block + zip.copyOfRange(centralDirectory, zip.size)
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(result.size - 22 + 16, centralDirectory + block.size)
        return result
    }

    private fun prefixed(bytes: ByteArray): ByteArray =
        ByteBuffer.allocate(4 + bytes.size).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).put(bytes).array()

    /** A compiled manifest whose root carries package, versionCode, versionCodeMajor and versionName. */
    private fun manifest(): ByteArray {
        val strings = listOf(
            "manifest", "package", "com.example.app", "versionCode", "versionCodeMajor", "versionName", "7.0",
        )
        val data = ByteArrayOutputStream()
        val offsets = strings.map { text ->
            data.size().also {
                data.write(byteArrayOf(text.length.toByte(), text.length.toByte()))
                data.write(text.toByteArray() + 0)
            }
        }
        while (data.size() % 4 != 0) data.write(0)
        // name index, raw string index (-1 for typed), type, data
        val attributes = listOf(
            listOf(1, 2, 0x03, 2),
            listOf(3, -1, 0x10, 7),
            listOf(4, -1, 0x10, 1),
            listOf(5, 6, 0x03, 6),
        )
        val poolSize = 28 + offsets.size * 4 + data.size()
        val elementSize = 36 + attributes.size * 20
        val buffer = ByteBuffer.allocate(8 + poolSize + elementSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(0x0003).putShort(8).putInt(buffer.capacity())
        buffer.putShort(0x0001).putShort(28).putInt(poolSize)
        buffer.putInt(strings.size).putInt(0).putInt(0x100)
        buffer.putInt(28 + offsets.size * 4).putInt(0)
        offsets.forEach(buffer::putInt)
        buffer.put(data.toByteArray())
        buffer.putShort(0x0102).putShort(16).putInt(elementSize).putInt(1).putInt(-1)
        buffer.putInt(-1).putInt(0)
        buffer.putShort(20).putShort(20).putShort(attributes.size.toShort())
        buffer.putShort(0).putShort(0).putShort(0)
        attributes.forEach { (name, raw, type, value) ->
            buffer.putInt(-1).putInt(name).putInt(raw)
            buffer.putShort(8).put(0).put(type.toByte()).putInt(value)
        }
        return buffer.array()
    }

    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        val CERTIFICATE = ByteArray(300) { (it * 13).toByte() }
    }
}
