package app.tekit.e2e

import com.github.luben.zstd.ZstdInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Proves the zstd-jni Android AAR really loads its native library in the App process. This is the
 * same code path the self-update unpacker uses before it reads the tar entries.
 */
class UpdatePackageTest {
    @Test
    fun zstdStreamDecodesInTheAppProcess() {
        val output = ByteArrayOutputStream()
        ZstdInputStream(ByteArrayInputStream(FRAME)).use { zstd -> zstd.copyTo(output) }
        assertEquals(RAW.length, output.size())
        assertEquals(RAW, output.toString(Charsets.UTF_8.name()))
        evidence("zstd frame of ${FRAME.size} bytes decoded to ${output.size()} bytes in the App process")
    }

    private companion object {
        /** `Zstd.compress` of RAW, generated once and fixed so the test needs no asset. */
        val FRAME = byteArrayOf(
            0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0x60, 0xa5.toByte(), 0x00, 0xed.toByte(),
            0x00, 0x00, 0xb0.toByte(), 0x74, 0x65, 0x6b, 0x69, 0x74, 0x2d, 0x75, 0x70, 0x64,
            0x61, 0x74, 0x65, 0x2d, 0x70, 0x61, 0x63, 0x6b, 0x61, 0x67, 0x65, 0x2d,
            0x0a, 0x01, 0x00, 0x19, 0x51, 0x9d.toByte(), 0x4c,
        )

        val RAW: String = buildString {
            repeat(20) { append("tekit-update-package-") }
            append('\n')
        }
    }
}
