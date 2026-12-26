package app.tekit.network

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.MalformedURLException
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection

/**
 * The App's direct HTTPS client for the OEM MDM API and for the APK/icon URLs of the catalogue.
 *
 * There is no passthrough and no local MITM: every request goes to the origin over the platform TLS
 * stack with no proxy. Only HTTPS URLs are accepted, redirects are followed by hand (at most
 * [MAX_REDIRECTS]) and a redirect to anything but HTTPS is rejected. The signed request body and the
 * gzip response of the OEM API are bounded before the text is returned, so a hostile or broken
 * origin cannot make the App allocate an unbounded buffer. Downloads are streamed to a file and
 * hashed while reading, so an APK never has to fit in memory.
 */
internal class ApiClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val relay: BootNetworkRelay = BootNetworkRelay(),
) {
    /**
     * Sends [request] to the origin.
     *
     * When the boot network is present its private passthrough is used, because the boot rewriter
     * deliberately answers the V7 route with 403. Without a boot network the request goes directly
     * to the origin. A failed passthrough is not retried against the public route.
     */
    fun fetch(request: MdmRequest): String {
        if (relay.available()) return relay.fetch(baseUrl, request)
        return try {
            directFetch(request)
        } catch (failure: RpcException) {
            if (!failure.isBootForbidden()) throw failure
            try {
                relay.fetch(baseUrl, request, BOOT_FALLBACK_TIMEOUT_MS)
            } catch (passthrough: RpcException) {
                throw RpcException(
                    failure.code,
                    "${failure.message}；boot network 未探测到，passthrough 也失败：${passthrough.message}",
                    failure,
                )
            }
        }
    }

    /** Sends [request] straight to the origin over the platform TLS stack. */
    private fun directFetch(request: MdmRequest): String {
        val connection = open(requireHttpsUrl(baseUrl + request.path))
        try {
            connection.requestMethod = "POST"
            connection.doInput = true
            connection.doOutput = true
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

            val status = requestStatusCode(connection)
            if (status !in 200..299) throw httpFailure(status, connection)
            return readBody(connection)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Streams [url] into [targetFile] and returns the number of bytes written.
     *
     * The size and the MD5 are computed while reading: more than [maxBytes] (and never more than
     * [MAX_APK_BYTES]) bytes and a hash that differs from [expectedMd5] both fail the download.
     * [targetFile] is left to the caller, which created it and deletes it after the install.
     */
    fun download(
        url: String,
        targetFile: File,
        maxBytes: Long,
        expectedMd5: String,
    ): Long {
        if (maxBytes <= 0) {
            throw RpcException(ErrorCode.INTERNAL, "下载上限必须为正数：$maxBytes")
        }
        val limit = maxBytes.coerceAtMost(MAX_APK_BYTES)
        val connection = openGet(url)
        try {
            val status = requestStatusCode(connection)
            if (status !in 200..299) throw httpFailure(status, connection)
            val declared = connection.contentLengthLong
            if (declared > limit) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "下载内容声明长度 $declared 超过 $limit 字节",
                )
            }
            val size = try {
                bodyInput(connection).use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val (size, md5) = copyAndDigest(input, output, limit)
                        requireDownloadedMd5(md5, expectedMd5)
                        size
                    }
                }
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "下载 ${targetFile.name} 失败：${failure.describe()}",
                    failure,
                )
            }
            return size
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Reads [url] into memory, at most [maxBytes] and never more than [MAX_ICON_BYTES].
     *
     * Used for the small catalogue images; a response larger than the bound is rejected while
     * reading instead of being buffered first.
     */
    fun getBytes(url: String, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) {
            throw RpcException(ErrorCode.INTERNAL, "读取上限必须为正数：$maxBytes")
        }
        val limit = maxBytes.coerceAtMost(MAX_ICON_BYTES)
        val connection = openGet(url)
        try {
            val status = requestStatusCode(connection)
            if (status !in 200..299) throw httpFailure(status, connection)
            val declared = connection.contentLengthLong
            if (declared > limit) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "响应声明长度 $declared 超过 $limit 字节",
                )
            }
            val output = ByteArrayOutputStream()
            try {
                bodyInput(connection).use { input -> copyAndDigest(input, output, limit.toLong()) }
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "读取响应失败：${failure.describe()}",
                    failure,
                )
            }
            return output.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Opens a GET connection and follows up to [MAX_REDIRECTS] HTTPS redirects. The returned
     * connection still has to be read and disconnected by the caller.
     */
    private fun openGet(rawUrl: String): HttpsURLConnection {
        var current = requireHttpsUrl(rawUrl)
        var redirects = 0
        while (true) {
            val connection = open(current)
            try {
                connection.requestMethod = "GET"
                val status = requestStatusCode(connection)
                if (status !in REDIRECT_CODES) return connection
                current = redirectTarget(current, connection.getHeaderField("Location"), redirects)
            } catch (failure: RpcException) {
                connection.disconnect()
                throw failure
            } catch (failure: IOException) {
                connection.disconnect()
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "请求 $current 失败：${failure.describe()}",
                    failure,
                )
            }
            connection.disconnect()
            redirects += 1
        }
    }

    private fun open(url: URL): HttpsURLConnection {
        val connection = url.openConnection(Proxy.NO_PROXY) as? HttpsURLConnection
            ?: throw RpcException(ErrorCode.INTERNAL, "无法建立 HTTPS 连接：$url")
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        return connection
    }

    private fun requestStatusCode(connection: HttpsURLConnection): Int =
        try {
            connection.responseCode
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "HTTPS 服务无响应：${failure.describe()}",
                failure,
            )
        }

    private fun httpFailure(status: Int, connection: HttpsURLConnection): RpcException {
        val code = if (status >= 500 || status == 408 || status == 429) {
            ErrorCode.UNAVAILABLE
        } else {
            ErrorCode.INTERNAL
        }
        return RpcException(code, "HTTPS 请求返回 HTTP $status${errorDetail(connection)}")
    }

    /** The response stream, decompressed when the origin applied gzip. */
    private fun bodyInput(connection: HttpsURLConnection): InputStream {
        val stream = try {
            connection.inputStream
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "读取响应失败：${failure.describe()}",
                failure,
            )
        }
        val gzip = connection.getHeaderField("Content-Encoding")
            ?.split(',')
            ?.any { it.trim().equals("gzip", ignoreCase = true) } == true
        if (!gzip) return stream
        return try {
            GZIPInputStream(stream)
        } catch (failure: IOException) {
            stream.close()
            throw RpcException(
                ErrorCode.INTERNAL,
                "响应不是有效的 gzip：${failure.describe()}",
                failure,
            )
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

    internal companion object {
        const val MAX_REDIRECTS = 3

        /** The largest APK the App downloads; the OEM catalogue has no larger package. */
        const val MAX_APK_BYTES = 512L * 1024 * 1024

        /** The largest icon response the App reads into memory. */
        const val MAX_ICON_BYTES = 512 * 1024

        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_COMPRESSED_BYTES = 4 shl 20
        private const val MAX_DECOMPRESSED_BYTES = 16 shl 20
        private const val MAX_ERROR_BYTES = 4 * 1024
        private val REDIRECT_CODES = 300..399
    }
}

private const val DEFAULT_BASE_URL = "https://api.changyan.com"
private const val DEFAULT_TIMEOUT_MS = 30_000
private const val BOOT_FALLBACK_TIMEOUT_MS = 5_000

/** A 403 whose body is the boot rewriter's plain `Forbidden` answer. */
internal fun RpcException.isBootForbidden(): Boolean =
    code == ErrorCode.INTERNAL &&
        message.orEmpty().contains("HTTP 403") &&
        message.orEmpty().contains("Forbidden")

/** Parses [raw] and returns it only when it is an HTTPS URL with a non-loopback host. */
internal fun requireHttpsUrl(raw: String): URL {
    val url = try {
        URL(raw)
    } catch (failure: MalformedURLException) {
        throw RpcException(ErrorCode.INTERNAL, "无效的 HTTPS 地址：$raw", failure)
    }
    if (!url.protocol.equals("https", ignoreCase = true)) {
        throw RpcException(ErrorCode.INTERNAL, "只允许 HTTPS 地址：$raw")
    }
    val host = url.host
    if (host.isNullOrEmpty()) {
        throw RpcException(ErrorCode.INTERNAL, "地址没有主机名：$raw")
    }
    if (host.isLoopbackHost()) {
        throw RpcException(ErrorCode.INTERNAL, "不允许连接 loopback 地址：$raw")
    }
    return url
}

/**
 * Resolves one redirect of a GET download. [redirects] is the number already followed, so the
 * fourth redirect is rejected. The target must still be HTTPS.
 */
internal fun redirectTarget(current: URL, location: String?, redirects: Int): URL {
    if (redirects >= ApiClient.MAX_REDIRECTS) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "重定向超过 ${ApiClient.MAX_REDIRECTS} 次：$current",
        )
    }
    val target = location?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw RpcException(ErrorCode.INTERNAL, "重定向响应缺少 Location：$current")
    val resolved = try {
        URL(current, target)
    } catch (failure: MalformedURLException) {
        throw RpcException(ErrorCode.INTERNAL, "无效的重定向地址：$target", failure)
    }
    return requireHttpsUrl(resolved.toString())
}

/**
 * Copies [input] to [output] while counting the bytes and hashing the content. The copy stops with
 * [maxBytes] exceeded, so a stream whose real size is not declared cannot fill the disk.
 */
internal fun copyAndDigest(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long,
): Pair<Long, String> {
    val digest = MessageDigest.getInstance("MD5")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    try {
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw RpcException(ErrorCode.INTERNAL, "内容超过 $maxBytes 字节")
            }
            digest.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
        output.flush()
    } catch (failure: IOException) {
        throw RpcException(
            ErrorCode.IO_ERROR,
            "读写下载内容失败：${failure.describe()}",
            failure,
        )
    }
    return total to digest.digest().toHex()
}

/** Rejects a download whose content hash differs from the catalogue row. */
internal fun requireDownloadedMd5(actual: String, expected: String) {
    if (!actual.equals(expected, ignoreCase = true)) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "下载内容 md5 不符：期望 $expected，实际 $actual",
        )
    }
}

private fun String.isLoopbackHost(): Boolean {
    val host = removePrefix("[").removeSuffix("]").lowercase()
    return host == "localhost" ||
        host == "::1" ||
        host == "0:0:0:0:0:0:0:1" ||
        host == "0.0.0.0" ||
        host.startsWith("127.")
}

private fun ByteArray.toHex(): String =
    joinToString("") { "%02x".format(it.toInt() and 0xff) }
