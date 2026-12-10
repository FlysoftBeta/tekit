package app.tekit.install

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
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
import org.junit.Assert.fail
import org.junit.Test

class VolumeInputStreamTest {
    private val root: File = Files.createTempDirectory("volumes").toFile()

    // Random bytes do not compress, so the archive stays large enough to split into several volumes.
    private val contents = mapOf(
        "tekit.apk" to Random(1).nextBytes(300_000),
        "tekrootd" to Random(2).nextBytes(50_000),
        "teksystemd" to "#!/system/bin/sh\n".toByteArray(),
        "version.json" to "{}".toByteArray(),
    )

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun wholePackageNeverAsksForVolume() {
        val archive = File(root, "tekit-update.tar.zst").apply { writeBytes(archive()) }
        val requested = mutableListOf<Int>()

        unpack(VolumeInputStream(archive) { number -> requested += number; fail(); archive })

        assertEquals(emptyList<Int>(), requested)
        assertExtracted()
    }

    @Test
    fun splitPackageAsksForEachFollowingVolume() {
        val volumes = split(archive(), 3)
        val requested = mutableListOf<Int>()

        unpack(VolumeInputStream(volumes[0]) { number -> requested += number; volumes[number - 1] })

        assertEquals(listOf(2, 3), requested)
        assertExtracted()
    }

    @Test
    fun cancelledVolumeStopsUnpacking() {
        val volumes = split(archive(), 2)

        try {
            unpack(VolumeInputStream(volumes[0]) { throw RpcException(ErrorCode.BAD_REQUEST, "cancelled") })
            fail()
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        }
    }

    private fun unpack(input: VolumeInputStream) {
        input.use { UpdatePackage.unpack(it, File(root, "out").apply { mkdirs() }) }
    }

    private fun assertExtracted() {
        for ((name, bytes) in contents) {
            assertArrayEquals(name, bytes, File(root, "out/$name").readBytes())
        }
    }

    private fun archive(): ByteArray {
        val output = ByteArrayOutputStream()
        TarArchiveOutputStream(ZstdOutputStream(output)).use { tar ->
            for ((name, bytes) in contents) {
                val entry = TarArchiveEntry("tekit/current/$name").apply { size = bytes.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        return output.toByteArray()
    }

    private fun split(bytes: ByteArray, count: Int): List<File> {
        val size = (bytes.size + count - 1) / count
        return (0 until count).map { index ->
            val end = minOf(bytes.size, (index + 1) * size)
            File(root, "tekit-update.tar.zst.%03d".format(index + 1)).apply {
                writeBytes(bytes.copyOfRange(index * size, end))
            }
        }
    }
}
