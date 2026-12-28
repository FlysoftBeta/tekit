package app.tekit.network

import app.tekit.protocol.BootPassthroughRequest
import app.tekit.protocol.BootPassthroughResponse
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import app.tekit.vpn.BuildConfig as VpnBuildConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.net.URL
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.Serializable

/** The boot host's answer to the private status request. */
@Serializable
private data class BootNetworkStatus(
    val network: String,
    val role: String,
    val version: Int,
)


/**
 * The App's client of the boot host's private passthrough.
 *
 * A boot network terminates the device's TLS for `api.changyan.com` and deliberately answers the
 * V7 application-list route with `403`. When [available] proves the boot host is present, [fetch]
 * sends the already-signed request to the private listener, which forwards it to the origin and
 * returns the origin response; the public rewriter route is never consulted. Without a boot network
 * [ApiClient] stays on its direct origin path.
 *
 * The private listener uses the combined rewriter certificate, so every connection pins that
 * certificate instead of the system trust store. A failed passthrough is reported, never retried
 * against the public route: that would only return the 403 this path exists to avoid.
 */
internal class BootNetworkRelay(
    pem: String = VpnBuildConfig.DEFAULT_REWRITER_PEM,
    private val statusUrl: String = Endpoints.NETWORK_STATUS_URL,
    private val passthroughUrl: String = Endpoints.NETWORK_PASSTHROUGH_URL,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val socketFactory = PinnedTls.socketFactory(pem)
    private var probeAt = 0L
    private var probeResult = false

    /** Cached boot-network probe; a missing certificate or a failed probe means "not present". */
    @Synchronized
    fun available(): Boolean {
        if (socketFactory == null) return false
        val now = clock()
        if (probeAt != 0L && now - probeAt < PROBE_TTL_MS) return probeResult
        probeResult = probe()
        probeAt = now
        return probeResult
    }

    /** Relays [request] through the boot host and returns the origin body as UTF-8 text. */
    fun fetch(
        baseUrl: String,
        request: MdmRequest,
        timeoutMs: Int = TIMEOUT_MS,
    ): String {
        val factory = socketFactory
            ?: throw RpcException(ErrorCode.INTERNAL, "the boot network certificate is missing")
        val frame = BootPassthroughRequest(
            method = "POST",
            url = baseUrl + request.path,
            headers = (request.headers + ("Accept-Encoding" to "identity") + ("Connection" to "close"))
                .map { (name, value) -> listOf(name, value) },
            bodyBase64 = Base64.getEncoder().encodeToString(request.body),
        )
        val payload = try {
            WireJson.json.encodeToString(BootPassthroughRequest.serializer(), frame)
                .toByteArray(Charsets.UTF_8)
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.INTERNAL, "无法编码 boot network 请求：${failure.describe()}", failure)
        }
        if (payload.size > MAX_FRAME_BYTES) {
            throw RpcException(ErrorCode.INTERNAL, "boot network 请求超过 $MAX_FRAME_BYTES 字节")
        }
        val connection = open(passthroughUrl, factory, timeoutMs)
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Content-Length", payload.size.toString())
            try {
                connection.outputStream.use { output -> output.write(payload) }
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "发送 boot network 请求失败：${failure.describe()}",
                    failure,
                )
            }
            val status = responseCode(connection)
            if (status !in 200..299) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "boot network passthrough 返回 HTTP $status",
                )
            }
            val text = try {
                connection.inputStream.use { input ->
                    String(readBounded(input, MAX_FRAME_BYTES), Charsets.UTF_8)
                }
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "读取 boot network 响应失败：${failure.describe()}",
                    failure,
                )
            }
            val response = try {
                WireJson.json.decodeFromString(BootPassthroughResponse.serializer(), text)
            } catch (failure: IllegalArgumentException) {
                throw RpcException(
                    ErrorCode.PROTOCOL,
                    "boot network 响应格式无效：${failure.describe()}",
                    failure,
                )
            }
            if (response.status !in 200..299) {
                throw RpcException(originCode(response.status), "OEM 服务返回 HTTP ${response.status}")
            }
            val body = try {
                Base64.getDecoder().decode(response.bodyBase64)
            } catch (failure: IllegalArgumentException) {
                throw RpcException(
                    ErrorCode.PROTOCOL,
                    "boot network 响应体不是 Base64：${failure.describe()}",
                    failure,
                )
            }
            markAvailable()
            return decodeBody(response.headers, body)
        } finally {
            connection.disconnect()
        }
    }

    /** Records a successful passthrough so the next call skips the status probe. */
    @Synchronized
    private fun markAvailable() {
        probeResult = true
        probeAt = clock()
    }

    private fun probe(): Boolean {
        val factory = socketFactory ?: return false
        val connection = try {
            open(statusUrl, factory, PROBE_TIMEOUT_MS)
        } catch (failure: Exception) {
            return false
        }
        return try {
            if (responseCode(connection) != HttpsURLConnection.HTTP_OK) {
                return false
            }
            val text = connection.inputStream.use { input ->
                String(readBounded(input, MAX_STATUS_BYTES), Charsets.UTF_8)
            }
            val status = try {
                WireJson.json.decodeFromString(BootNetworkStatus.serializer(), text)
            } catch (failure: IllegalArgumentException) {
                return false
            }
            status.network == Endpoints.NETWORK_STATUS_NETWORK &&
                status.role == Endpoints.NETWORK_STATUS_ROLE &&
                status.version == Endpoints.NETWORK_STATUS_VERSION
        } catch (failure: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }

    private fun open(
        url: String,
        factory: javax.net.ssl.SSLSocketFactory,
        timeoutMs: Int,
    ): HttpsURLConnection {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as? HttpsURLConnection
            ?: throw RpcException(ErrorCode.INTERNAL, "无法建立 boot network HTTPS 连接：$url")
        connection.sslSocketFactory = factory
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        return connection
    }

    private fun responseCode(connection: HttpsURLConnection): Int = try {
        connection.responseCode
    } catch (failure: IOException) {
        throw RpcException(
            ErrorCode.UNAVAILABLE,
            "boot network 无响应：${failure.describe()}",
            failure,
        )
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                throw RpcException(ErrorCode.INTERNAL, "boot network 响应超过 $limit 字节")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    /** Decodes the origin body using the headers returned by the boot host. */
    private fun decodeBody(headers: List<List<String>>, body: ByteArray): String {
        val gzip = headers.any { pair ->
            pair.size == 2 &&
                pair[0].equals("content-encoding", ignoreCase = true) &&
                pair[1].split(',').any { it.trim().equals("gzip", ignoreCase = true) }
        }
        if (!gzip) return String(body, Charsets.UTF_8)
        val output = ByteArrayOutputStream()
        try {
            GZIPInputStream(ByteArrayInputStream(body)).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw RpcException(
                            ErrorCode.INTERNAL,
                            "boot network 响应解压后超过 $MAX_DECOMPRESSED_BYTES 字节",
                        )
                    }
                    output.write(buffer, 0, read)
                }
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "boot network 响应不是有效的 gzip：${failure.describe()}",
                failure,
            )
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private companion object {
        const val TIMEOUT_MS = 30_000
        const val PROBE_TIMEOUT_MS = 3_000
        const val PROBE_TTL_MS = 30_000L
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_STATUS_BYTES = 64 * 1024
        const val MAX_FRAME_BYTES = 32 shl 20
        const val MAX_DECOMPRESSED_BYTES = 16 shl 20

        fun originCode(status: Int): ErrorCode =
            if (status >= 500 || status == 408 || status == 429) {
                ErrorCode.UNAVAILABLE
            } else {
                ErrorCode.INTERNAL
            }
    }
}
