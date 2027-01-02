package app.tekit.update

import com.github.luben.zstd.ZstdOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The streaming composite package reader. */
class UpdatePackageTest {
    private val root: File = Files.createTempDirectory("update-package").toFile()
    private val apk = Random(1).nextBytes(200_000)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun acceptsWholePackagesAndTwoOrThreeDigitVolumes() {
        assertTrue(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst"))
        assertTrue(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst.00"))
        assertTrue(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst.99"))
        assertTrue(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst.999"))
        assertFalse(UpdatePackage.isPackageFile("tekit.apk"))
        assertFalse(UpdatePackage.isPackageFile("tekit-2.0.0-55.zst"))
        assertFalse(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst.0"))
        assertFalse(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst.0000"))
        assertFalse(UpdatePackage.isPackageFile("tekit-2.0.0-55.tar.zst.00.tmp"))
    }

    @Test
    fun extractsTheApkFromAWholePackageAndIgnoresOtherEntries() {
        val whole = whole("tekit-2.0.0-55.tar.zst")

        val extracted = stream(whole)

        assertArrayEquals(apk, extracted)
        assertEquals(listOf(whole.name), root.list()!!.toList())
    }

    @Test
    fun clearsOnlyAbandonedSelfUpdateApks() {
        val whole = whole("tekit-2.0.0-55.tar.zst")
        val cache = File(root, "cache").apply { mkdir() }
        val extracted = File(cache, "package-42.apk").apply { writeBytes(apk) }
        val staged = File(cache, "0123456789abcdef0123456789abcdef.apk").apply { writeBytes(apk) }
        val unrelated = File(cache, "other.apk").apply { writeBytes(apk) }
        val directory = File(cache, "package-43.apk").apply { mkdir() }

        UpdatePackage.clearAbandonedApks(cache)
        UpdatePackage.clearAbandonedApks(cache)

        assertFalse(extracted.exists())
        assertFalse(staged.exists())
        assertTrue(unrelated.isFile)
        assertTrue(directory.isDirectory)
        assertTrue(whole.isFile)
    }

    @Test
    fun extractsTheApkFromTheFirstVolumeWithUserPickedFollowingVolumes() {
        val volumes = split("tekit-2.0.0-55.tar.zst", 3, root)
        val requested = mutableListOf<Int>()

        val extracted = stream(volumes.first(), nextVolume = { number ->
            requested += number
            volumes[number - 1]
        })

        assertArrayEquals(apk, extracted)
        assertEquals(listOf(2, 3), requested)
    }

    @Test
    fun readsOnlyTheManuallyPickedNextVolume() {
        val archive = packageBytes()
        val firstHalf = archive.size / 2
        val first = File(root, "tekit-2.0.0-55.tar.zst.00").apply {
            writeBytes(archive.copyOfRange(0, firstHalf))
        }
        // The next volume lives in another directory, so sibling lookup cannot find it.
        val secondDirectory = File(root, "picked").apply { mkdirs() }
        val second = File(secondDirectory, "tekit-2.0.0-55.tar.zst.01").apply {
            writeBytes(archive.copyOfRange(firstHalf, archive.size))
        }

        val extracted = stream(first, nextVolume = { number ->
            assertEquals(2, number)
            second
        })

        assertArrayEquals(apk, extracted)
    }

    @Test
    fun rejectsASecondVolumeAsTheFirstSelectionWithoutOpeningTheFirstVolume() {
        // Only .01 exists; reading .00 would fail before the selection check.
        val second = File(root, "tekit-2.0.0-55.tar.zst.01").apply { writeBytes(packageBytes()) }

        val error = assertThrows(IllegalArgumentException::class.java) {
            stream(second)
        }

        assertTrue(error.message!!.contains("volume 2"))
        assertTrue(error.message!!.contains(".00"))
    }

    @Test
    fun propagatesAVolumeRequestThatTheUserCancelled() {
        val first = split("tekit-2.0.0-55.tar.zst", 2, root).first()

        val error = assertThrows(IllegalArgumentException::class.java) {
            stream(first, nextVolume = { number ->
                throw IllegalArgumentException("volume $number cancelled")
            })
        }

        assertTrue(error.message!!.contains("volume 2 cancelled"))
    }

    @Test
    fun rejectsAPackageWithoutTheApk() {
        val packageFile = File(root, "tekit-2.0.0-55.tar.zst").apply {
            writeBytes(
                packageBytes(
                    listOf(
                        "tekit/" to ByteArray(0),
                        "tekit/boot/installer.js" to "boot".toByteArray(),
                        "tekit/README.txt" to "readme".toByteArray(),
                    ),
                ),
            )
        }

        val error = assertThrows(IllegalArgumentException::class.java) {
            stream(packageFile)
        }

        assertTrue(error.message!!.contains(UpdatePackage.APK_ENTRY))
    }

    @Test
    fun rejectsAnEmptyApk() {
        val packageFile = File(root, "tekit-2.0.0-55.tar.zst").apply {
            writeBytes(packageBytes(listOf(UpdatePackage.APK_ENTRY to ByteArray(0))))
        }

        val error = assertThrows(IllegalArgumentException::class.java) {
            stream(packageFile)
        }

        assertTrue(error.message!!.contains("empty"))
    }

    @Test
    fun rejectsPathTraversalAbsolutePathsAndBackslashes() {
        val traversal = File(root, "traversal.tar.zst").apply {
            writeBytes(packageBytes(listOf("../evil.apk" to "evil".toByteArray())))
        }
        assertRejected(traversal, "../evil.apk")

        // TarArchiveEntry normalizes absolute paths and backslashes, so patch the raw header.
        val absolute = tamperedPackage { tar, index -> tar[index] = '/'.code.toByte() }
        assertRejected(absolute, "/tekit/update/tekit.apk")

        val backslash = tamperedPackage { tar, index ->
            tar[index + "tekit".length] = '\\'.code.toByte()
        }
        assertRejected(backslash, "tekit\\update\\tekit.apk")
    }

    private fun assertRejected(packageFile: File, label: String) {
        val error = assertThrows(IllegalArgumentException::class.java) {
            stream(packageFile)
        }
        assertTrue("$label: ${error.message}", error.message!!.contains("safe path"))
    }

    @Test
    fun rejectsAnApkAboveTheLimit() {
        val packageFile = File(root, "tekit-2.0.0-55.tar.zst").apply {
            writeBytes(packageBytes(listOf(UpdatePackage.APK_ENTRY to Random(2).nextBytes(64))))
        }

        val error = assertThrows(IllegalArgumentException::class.java) {
            stream(packageFile, maxApkBytes = 16)
        }

        assertTrue(error.message!!.contains("limit"))
    }

    @Test
    fun rejectsAnInvalidEntryAfterStreamingTheApk() {
        val packageFile = File(root, "invalid-tail.tar.zst").apply {
            writeBytes(packageBytes(listOf(UpdatePackage.APK_ENTRY to apk, "../evil" to ByteArray(1))))
        }
        val output = ByteArrayOutputStream()

        assertThrows(IllegalArgumentException::class.java) {
            UpdatePackage.streamApk(packageFile, output, neverVolume)
        }
        assertArrayEquals(apk, output.toByteArray())
    }

    private fun stream(
        file: File,
        nextVolume: (Int) -> File = neverVolume,
        maxApkBytes: Long = app.tekit.protocol.UpdateToken.MAX_APK_BYTES,
    ): ByteArray = ByteArrayOutputStream().also {
        UpdatePackage.streamApk(file, it, nextVolume, maxApkBytes)
    }.toByteArray()

    private fun whole(name: String): File =
        File(root, name).apply { writeBytes(packageBytes()) }

    private fun packageBytes(
        entries: List<Pair<String, ByteArray>> = defaultEntries(),
    ): ByteArray = compress(tarBytes(entries))

    private fun tarBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val output = ByteArrayOutputStream()
        TarArchiveOutputStream(output).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ((name, bytes) in entries) {
                val entry = TarArchiveEntry(name)
                if (!entry.isDirectory) entry.size = bytes.size.toLong()
                tar.putArchiveEntry(entry)
                if (bytes.isNotEmpty()) tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        return output.toByteArray()
    }

    private fun compress(tar: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        ZstdOutputStream(output).use { it.write(tar) }
        return output.toByteArray()
    }

    /** Rewrites the name bytes of the single APK header in [tar]. */
    private fun tamperedPackage(transform: (tar: ByteArray, index: Int) -> Unit): File {
        val tar = tarBytes(listOf(UpdatePackage.APK_ENTRY to "evil".toByteArray()))
        val index = String(tar, Charsets.ISO_8859_1).indexOf(UpdatePackage.APK_ENTRY)
        check(index >= 0) { "the APK header is missing from the fixture" }
        transform(tar, index)
        return File(root, "tampered-${System.nanoTime()}.tar.zst").apply {
            writeBytes(compress(tar))
        }
    }

    private fun defaultEntries(): List<Pair<String, ByteArray>> =
        listOf(
            "tekit/" to ByteArray(0),
            "tekit/boot/" to ByteArray(0),
            "tekit/boot/installer.js" to "console.log('boot')".toByteArray(),
            "tekit/cert/iflytek.pem" to "certificate".toByteArray(),
            UpdatePackage.APK_ENTRY to apk,
            "tekit/README.txt" to "tekit".toByteArray(),
            "tekit/SHA256SUMS" to "checksums".toByteArray(),
        )

    private fun split(prefix: String, count: Int, directory: File): List<File> {
        val archive = packageBytes()
        val size = (archive.size + count - 1) / count
        return (0 until count).map { index ->
            val start = index * size
            val end = minOf(archive.size, start + size)
            File(directory, "$prefix.${"%02d".format(index)}").apply {
                writeBytes(archive.copyOfRange(start, end))
            }
        }
    }

    private companion object {
        val neverVolume: (Int) -> File = { number ->
            error("unexpected volume request $number")
        }
    }
}
