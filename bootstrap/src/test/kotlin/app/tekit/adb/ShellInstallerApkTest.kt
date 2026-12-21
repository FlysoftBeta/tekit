package app.tekit.adb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ShellInstallerApkTest {
    private val verifiedBytes = "abc".encodeToByteArray()
    private val expectedSize = verifiedBytes.size.toLong()
    private val expectedSha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test
    fun copiesBytesMatchingThePreflightDigest() {
        val output = ByteArrayOutputStream()
        copyVerifiedApk(verifiedBytes.inputStream(), output, expectedSize, expectedSha256)
        assertArrayEquals(verifiedBytes, output.toByteArray())
    }

    @Test
    fun rejectsDifferentBytesOfTheSameSize() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            copyVerifiedApk("abd".byteInputStream(), ByteArrayOutputStream(), expectedSize, expectedSha256)
        }
        assertEquals("the staged APK SHA-256 differs from the APK checked before installation", failure.message)
    }

    @Test
    fun rejectsAStreamShorterThanTheSessionLength() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            copyVerifiedApk("ab".byteInputStream(), ByteArrayOutputStream(), expectedSize, expectedSha256)
        }
        assertEquals("the staged APK size changed during installation (expected 3 bytes, copied 2)", failure.message)
    }

    @Test
    fun propagatesAReadFailureEvenAfterCopyingAllExpectedBytes() {
        val failure = IOException("could not finish reading the APK")
        val input = object : ByteArrayInputStream(verifiedBytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (available() == 0) throw failure
                return super.read(buffer, offset, length)
            }
        }
        val output = ByteArrayOutputStream()
        assertSame(failure, assertThrows(IOException::class.java) {
            copyVerifiedApk(input, output, expectedSize, expectedSha256)
        })
        assertArrayEquals(verifiedBytes, output.toByteArray())
    }

    @Test
    fun propagatesAWriteFailure() {
        val failure = IOException("could not write session data")
        val output = object : OutputStream() {
            override fun write(value: Int) {
                throw failure
            }
        }
        assertSame(failure, assertThrows(IOException::class.java) {
            copyVerifiedApk(verifiedBytes.inputStream(), output, expectedSize, expectedSha256)
        })
    }
}
