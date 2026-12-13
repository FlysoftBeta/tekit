package app.tekit

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection

/**
 * The App's direct HTTPS client for the OEM MDM API.
 *
 * There is no passthrough and no local MITM: the POST goes to the origin over the platform TLS
 * stack. The request body is already signed by [MdmApi]. The response may be gzip, and both the
 * compressed and the decompressed size are bounded before the text is returned, so a hostile or
 * broken origin cannot make the App allocate an unbounded buffer.
 */
internal class MdmClient(
    private val baseUrl: String = BASE_URL,
    private val connectTimeoutMs: Int = TIMEOUT_MS,
    private val readTimeoutMs: Int = TIMEOUT_MS,
) {
    /** Sends [request] and returns the origin body as UTF-8 text. */
    fun fetch(request: MdmRequest): String {
        val url = URL(baseUrl + request.path)
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw RpcException(ErrorCode.INTERNAL, "OEM MDM 地址必须是 HTTPS：$url")
        }
        val connection = url.openConnection() as? HttpsURLConnection
            ?: throw RpcException(ErrorCode.INTERNAL, "无法建立 HTTPS 连接：$url")
        try {
            connection.requestMethod = "POST"
            connection.doInput = true
            connection.doOutput = true
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.setRequestProperty("Accept-Encoding", "gzip")

            try {
                connection.outputStream.use { output -> output.write(request.body) }
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "发送 OEM 请求失败：${failure.describe()}",
                    failure,
                )
            }

            val status = try {
                connection.responseCode
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "OEM 服务无响应：${failure.describe()}",
                    failure,
                )
            }
            if (status !in 200..299) {
                val code = if (status >= 500 || status == 408 || status == 429) {
                    ErrorCode.UNAVAILABLE
                } else {
                    ErrorCode.INTERNAL
                }
                throw RpcException(code, "OEM 服务返回 HTTP $status${errorDetail(connection)}")
            }
            return readBody(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun readBody(connection: HttpsURLConnection): String {
        val declared = connection.contentLengthLong
        if (declared > MAX_COMPRESSED_BYTES) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "OEM 响应声明的长度 $declared 超过 ${MAX_COMPRESSED_BYTES} 字节",
            )
        }
        val input = try {
            connection.inputStream
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "读取 OEM 响应失败：${failure.describe()}",
                failure,
            )
        }
        val gzip = connection.getHeaderField("Content-Encoding")
            ?.split(',')
            ?.any { it.trim().equals("gzip", ignoreCase = true) } == true
        return input.use { stream ->
            if (gzip) {
                decompressBounded(readBounded(stream, MAX_COMPRESSED_BYTES, "OEM 压缩响应"))
            } else {
                String(readBounded(stream, MAX_COMPRESSED_BYTES, "OEM 响应"), Charsets.UTF_8)
            }
        }
    }

    /**
     * Reads at most [limit] bytes; the check runs while reading so a declared length is not
     * trusted. The response is an OEM payload, so the bound is reported as a protocol violation.
     */
    private fun readBounded(input: InputStream, limit: Int, what: String): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) {
                    throw RpcException(ErrorCode.INTERNAL, "$what 超过 $limit 字节")
                }
                output.write(buffer, 0, read)
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "读取 OEM 响应失败：${failure.describe()}",
                failure,
            )
        }
        return output.toByteArray()
    }

    private fun decompressBounded(compressed: ByteArray): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        try {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
                while (true) {
                    val read = gzip.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw RpcException(
                            ErrorCode.INTERNAL,
                            "OEM 响应解压后超过 $MAX_DECOMPRESSED_BYTES 字节",
                        )
                    }
                    output.write(buffer, 0, read)
                }
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "OEM 响应不是有效的 gzip：${failure.describe()}",
                failure,
            )
        }
        return output.toString(Charsets.UTF_8.name())
    }

    /** A short, bounded excerpt of an error body for the readable message. */
    private fun errorDetail(connection: HttpsURLConnection): String {
        val stream = connection.errorStream ?: return ""
        val text = try {
            stream.use { input ->
                String(readBoundedQuietly(input, MAX_ERROR_BYTES), Charsets.UTF_8)
            }
        } catch (failure: IOException) {
            return ""
        }
        return text.takeIf { it.isNotBlank() }?.let { "：${it.trim()}" }.orEmpty()
    }

    private fun readBoundedQuietly(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) break
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private companion object {
        const val BASE_URL = "https://api.changyan.com"
        const val TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_COMPRESSED_BYTES = 4 shl 20
        const val MAX_DECOMPRESSED_BYTES = 16 shl 20
        const val MAX_ERROR_BYTES = 4 * 1024
    }
}
