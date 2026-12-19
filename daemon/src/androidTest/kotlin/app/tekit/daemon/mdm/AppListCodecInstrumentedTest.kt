package app.tekit.daemon.mdm

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class AppListCodecInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @Test
    fun decodesGzipFromAnAndroidPipe() {
        val payload = decodeFromPipe(gzip(SAMPLE_JSON.toByteArray()))

        assertEquals("com.example.sample", payload.dataList.single().packageName)
        assertEquals(listOf("com.example.keep"), payload.keepPackages)
    }

    @Test
    fun enforcesTheCompressedByteLimit() {
        val atLimit = withGzipComment(gzip(SAMPLE_JSON.toByteArray()), COMPRESSED_LIMIT)

        assertEquals("com.example.sample", decodeFromPipe(atLimit).dataList.single().packageName)
        assertBadRequest(atLimit.copyOf(COMPRESSED_LIMIT + 1), "$COMPRESSED_LIMIT compressed bytes")
    }

    @Test
    fun enforcesTheDecompressedByteLimit() {
        val json = SAMPLE_JSON.toByteArray()
        val paddingAtLimit = DECOMPRESSED_LIMIT - json.size

        val atLimit = decodeFromPipe(gzip(json, trailingSpaces = paddingAtLimit))

        assertEquals("com.example.sample", atLimit.dataList.single().packageName)
        assertBadRequest(
            gzip(json, trailingSpaces = paddingAtLimit + 1),
            "$DECOMPRESSED_LIMIT decompressed bytes",
        )
    }

    @Test
    fun rejectsEmptyInvalidGzipAndInvalidJsonUploads() {
        assertBadRequest(ByteArray(0), "upload is empty")
        assertBadRequest("not gzip".toByteArray(), "not valid gzip")
        assertBadRequest(gzip("{}".toByteArray()), "invalid app list payload")
    }

    @Test
    fun reportsReadFailureAndClosesTheDuplicate() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        read.use {
            write.use {
                // The write end cannot be read. The read end sees EOF only after every writer closes.
                val failure = assertThrows(RpcException::class.java) { AppListCodec.decode(write) }

                assertEquals(ErrorCode.IO_ERROR, failure.code)
                assertTrue(failure.cause is IOException)
                assertTrue("The caller's descriptor must remain open", write.fileDescriptor.valid())
            }

            val reader = StructPollfd().apply {
                fd = read.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            assertEquals(1, Os.poll(arrayOf(reader), 0))
            assertTrue(
                "The pipe must have no writers after the caller closes its descriptor",
                (reader.revents.toInt() and OsConstants.POLLHUP) != 0,
            )
        }
    }

    private fun decodeFromPipe(bytes: ByteArray): AppListPayload {
        val (read, write) = ParcelFileDescriptor.createPipe()
        return read.use {
            val send = FutureTask<Unit> {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) }
            }
            Thread(send, "app-list-test-writer").apply {
                isDaemon = true
                start()
            }

            val payload = runCatching { AppListCodec.decode(read) }
            assertTrue("The caller's descriptor must remain open", read.fileDescriptor.valid())
            send.get(5, TimeUnit.SECONDS)
            payload.getOrThrow()
        }
    }

    private fun assertBadRequest(bytes: ByteArray, expectedMessage: String) {
        val failure = assertThrows(RpcException::class.java) { decodeFromPipe(bytes) }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertTrue(failure.message, failure.message.orEmpty().contains(expectedMessage))
    }

    private fun gzip(bytes: ByteArray, trailingSpaces: Int = 0): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { stream ->
            stream.write(bytes)
            val spaces = ByteArray(64 * 1024) { 32 }
            var remaining = trailingSpaces
            while (remaining > 0) {
                val count = minOf(remaining, spaces.size)
                stream.write(spaces, 0, count)
                remaining -= count
            }
        }
        return output.toByteArray()
    }

    private fun withGzipComment(gzip: ByteArray, size: Int): ByteArray {
        val headerSize = 10
        val commentEnd = headerSize + size - gzip.size - 1
        return ByteArray(size).also { padded ->
            gzip.copyInto(padded, endIndex = headerSize)
            padded[3] = 0x10 // FCOMMENT marks a zero-terminated comment after the fixed header.
            padded.fill('x'.code.toByte(), fromIndex = headerSize, toIndex = commentEnd)
            gzip.copyInto(padded, destinationOffset = commentEnd + 1, startIndex = headerSize)
        }
    }

    private companion object {
        const val COMPRESSED_LIMIT = 4 * 1024 * 1024
        const val DECOMPRESSED_LIMIT = 16 * 1024 * 1024
        const val SAMPLE_JSON = """
            {
                "dataList": [{
                    "appId": 42,
                    "name": "Sample",
                    "iconUrl": "https://example.test/icon.png",
                    "packageName": "com.example.sample",
                    "downloadUrl": "https://example.test/app.apk",
                    "signature": "fedcba9876543210fedcba9876543210",
                    "md5": "0123456789abcdef0123456789abcdef",
                    "size": 1024,
                    "versionCode": 1,
                    "versionName": "1.0",
                    "rating": 4.5,
                    "source": 2
                }],
                "keepPackages": ["com.example.keep", " ", "com.example.keep"]
            }
        """
    }
}
