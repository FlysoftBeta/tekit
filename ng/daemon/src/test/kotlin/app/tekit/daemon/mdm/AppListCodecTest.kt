package app.tekit.daemon.mdm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppListCodecTest {
    @Test
    fun decodesAValidGzipPayload() {
        val payload = AppListCodec.decode(gzip(payloadJson().toByteArray()))

        assertEquals(1, payload.dataList.size)
        assertEquals("com.example.one", payload.dataList.single().packageName)
        assertEquals(listOf("com.example.kept"), payload.keepPackages)
        assertEquals(listOf("com.example.old"), payload.scope)
    }

    @Test
    fun rejectsAnEmptyUpload() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf { AppListCodec.decode(ByteArray(0)) }.code)
    }

    @Test
    fun rejectsACompressedUploadOverTheLimit() {
        val oversized = ByteArray(AppListCodec.MAX_COMPRESSED_BYTES + 1)

        val failure = failureOf {
            AppListCodec.readCompressed(ByteArrayInputStream(oversized))
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun rejectsADecompressedUploadOverTheLimit() {
        val oversized = ByteArray(AppListCodec.MAX_DECOMPRESSED_BYTES + 1)

        val failure = failureOf { AppListCodec.decode(gzip(oversized)) }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun rejectsNonGzipBytes() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf { AppListCodec.decode("not gzip".toByteArray()) }.code)
    }

    @Test
    fun rejectsUnknownFields() {
        val json = payloadJson().dropLast(1) + ""","extra":true}"""

        assertEquals(ErrorCode.BAD_REQUEST, failureOf { AppListCodec.decode(gzip(json.toByteArray())) }.code)
    }

    @Test
    fun rejectsAnEntryThatFailsValidation() {
        val json = payloadJson(packageName = "com/example/one")

        assertEquals(ErrorCode.BAD_REQUEST, failureOf { AppListCodec.decode(gzip(json.toByteArray())) }.code)
    }

    private fun failureOf(block: () -> Unit): RpcException =
        assertThrows(RpcException::class.java) { block() }

    private fun gzip(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(bytes) }
        return output.toByteArray()
    }

    private fun payloadJson(packageName: String = "com.example.one"): String =
        """{"dataList":[{""" +
            """"appId":42,"name":"Example","iconUrl":"https://example.test/icon.png",""" +
            """"packageName":"$packageName","downloadUrl":"https://example.test/app.apk",""" +
            """"signature":"fedcba9876543210fedcba9876543210",""" +
            """"md5":"0123456789abcdef0123456789abcdef","size":1024,"versionCode":1,""" +
            """"versionName":"1.0","rating":4.5,"source":2}],""" +
            """"keepPackages":["com.example.kept"],"scope":["com.example.old"]}"""
}
