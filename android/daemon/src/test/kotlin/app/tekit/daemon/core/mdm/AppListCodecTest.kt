package app.tekit.daemon.core.mdm

import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppListCodecTest {
    private fun gzip(text: String): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return output.toByteArray()
    }

    private fun entry(packageName: String) = AppListEntry(
        appId = 0,
        name = packageName,
        iconUrl = "",
        packageName = packageName,
        downloadUrl = "",
        signature = "",
        md5 = "",
        size = 0,
        versionCode = 1,
        versionName = "1",
        rating = 0.0,
        showHiding = 0,
        source = 0,
    )

    private fun payload(vararg packageNames: String, keep: List<String> = emptyList()): ByteArray = gzip(
        WireJson.json.encodeToString(
            AppListPayload.serializer(),
            AppListPayload(packageNames.map(::entry), keep),
        ),
    )

    @Test
    fun `a gzipped payload decodes into rows`() {
        val upload = AppListCodec.decode(
            payload("com.example.a", "com.example.b", keep = listOf("com.example.m")),
        )
        assertEquals(listOf("com.example.a", "com.example.b"), upload.rows.map { it.packageName })
        assertEquals(setOf("com.example.m"), upload.keepPackages)
    }

    @Test
    fun `a blank kept package is rejected`() {
        assertThrows(RpcException::class.java) { AppListCodec.decode(payload("com.example.a", keep = listOf(" "))) }
    }

    @Test
    fun `a payload without kept packages is rejected`() {
        val text = WireJson.json.encodeToString(
            AppListPayload.serializer(),
            AppListPayload(listOf(entry("a")), emptyList()),
        )
        val missing = text.replace(",\"keepPackages\":[]", "")
        assertThrows(RpcException::class.java) { AppListCodec.decode(gzip(missing)) }
    }

    @Test
    fun `an entry without a package name is rejected`() {
        assertThrows(RpcException::class.java) { AppListCodec.decode(payload("com.example.a", "")) }
    }

    @Test
    fun `duplicate package names are rejected`() {
        assertThrows(RpcException::class.java) {
            AppListCodec.decode(payload("com.example.a", "com.example.a"))
        }
    }

    @Test
    fun `unknown entry fields are rejected`() {
        val entry = """{"dataList":[{"packageName":"com.example.a","surprise":1}],"keepPackages":[]}"""
        assertThrows(RpcException::class.java) { AppListCodec.decode(gzip(entry)) }
    }

    @Test
    fun `a payload that is not gzip is rejected`() {
        assertThrows(RpcException::class.java) { AppListCodec.decode("not gzip".toByteArray(Charsets.UTF_8)) }
    }

    @Test
    fun `read returns the whole stream`() {
        val bytes = payload("a.app")
        assertEquals(bytes.toList(), AppListCodec.read(bytes.inputStream()).toList())
    }

    @Test
    fun `read rejects a stream over the compressed limit`() {
        val failure = assertThrows(RpcException::class.java) {
            AppListCodec.read(ByteArray(AppListCodec.MAX_COMPRESSED_BYTES + 1).inputStream())
        }
        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun `read accepts a stream of exactly the limit`() {
        assertEquals(
            AppListCodec.MAX_COMPRESSED_BYTES,
            AppListCodec.read(ByteArray(AppListCodec.MAX_COMPRESSED_BYTES).inputStream()).size,
        )
    }

    @Test
    fun `a failing stream is an IO error`() {
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("pipe broke")
        }
        val failure = assertThrows(RpcException::class.java) { AppListCodec.read(broken) }
        assertEquals(ErrorCode.IO_ERROR, failure.code)
    }
}
