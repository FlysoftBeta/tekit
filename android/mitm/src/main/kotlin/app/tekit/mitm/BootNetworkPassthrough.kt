package app.tekit.mitm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.NetworkStatus
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.PassthroughResponse
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** The probe found no boot network, or the shared WebSocket can no longer be used. */
class BootNetworkUnavailableException(message: String) : IOException(message)

/** One buffered origin response as seen by [BootNetworkPassthrough]. */
data class RelayedResponse(val status: Int, val headers: List<Pair<String, String>>, val body: ByteArray)

/**
 * Certificate-pinned client of the boot network's private API. [available] probes and caches the
 * status endpoint; [relay] multiplexes request frames over one shared WebSocket; [execute] uses the
 * relay when a boot network is present and a direct buffered origin request otherwise. Called from
 * MITM worker threads and from the local passthrough listener's threads.
 */
class BootNetworkPassthrough(
    certificatePem: String,
    private val statusUrl: String = Endpoints.NETWORK_STATUS_URL,
    private val passthroughUrl: String = Endpoints.NETWORK_PASSTHROUGH_URL,
) : Closeable {
    private val pinnedClient = buildPinnedClient(parseCertificate(certificatePem))
    private val probeClient = pinnedClient.newBuilder()
        .connectTimeout(PROBE_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(PROBE_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    private val directClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(DIRECT_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val requestIds = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableFuture<PassthroughResponse>>()
    private val lock = Any()
    private var socket: WebSocket? = null
    private var probeAt = 0L
    private var probeResult = false
    private var closed = false

    /** Cached result of the boot network's status probe; both outcomes are cached for 30 seconds. */
    fun available(): Boolean = synchronized(lock) {
        if (closed) {
            false
        } else {
            val now = System.nanoTime()
            if (probeAt == 0L || now - probeAt >= PROBE_TTL_NANOS) {
                probeResult = probe()
                probeAt = now
            }
            probeResult
        }
    }

    /**
     * Relays one request through the boot network and waits for its answer. Fails with
     * [BootNetworkUnavailableException] when no boot network is present; any other failure is an
     * [IOException] and must not be retried against the origin.
     */
    fun relay(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
    ): RelayedResponse {
        if (!available()) {
            throw BootNetworkUnavailableException("the boot network is not available")
        }
        if (body != null && body.size > MAX_BODY_BYTES) {
            throw IOException("the passthrough request body exceeds $MAX_BODY_BYTES bytes")
        }
        val id = requestIds.incrementAndGet()
        val frame = PassthroughRequest(
            id = id,
            method = method,
            url = url,
            headers = headers.map { (name, value) -> listOf(name, value) },
            bodyBase64 = body?.let { Base64.getEncoder().encodeToString(it) },
        )
        val text = WireJson.json.encodeToString(PassthroughRequest.serializer(), frame)
        if (text.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
            throw IOException("the passthrough frame exceeds $MAX_MESSAGE_BYTES bytes")
        }
        val response = CompletableFuture<PassthroughResponse>()
        var failedSocket: WebSocket? = null
        val sent = synchronized(lock) {
            if (closed) {
                throw IOException("the boot network passthrough is closed")
            }
            val current = socket ?: newSocketLocked()
            pending[id] = response
            val accepted = current.send(text)
            if (!accepted) {
                pending.remove(id)
                if (socket === current) {
                    socket = null
                }
                failedSocket = current
            }
            accepted
        }
        if (!sent) {
            failedSocket?.cancel()
            throw IOException("could not send the boot network passthrough frame")
        }
        return try {
            decode(id, response.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        } catch (error: TimeoutException) {
            response.cancel(false)
            throw IOException("the boot network passthrough timed out", error)
        } catch (error: ExecutionException) {
            throw IOException("the boot network passthrough failed", error.cause)
        } finally {
            pending.remove(id)
        }
    }

    /**
     * Uses the boot network when it is present and a direct buffered origin request otherwise. The
     * direct path is only for a device outside a boot-network environment, never a relay fallback.
     */
    fun execute(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
    ): RelayedResponse {
        if (body != null && body.size > MAX_BODY_BYTES) {
            throw IOException("the passthrough request body exceeds $MAX_BODY_BYTES bytes")
        }
        if (available()) {
            return relay(method, url, headers, body)
        }
        return direct(method, url, headers, body)
    }

    override fun close() {
        val (current, pendingFrames) = synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            val current = socket
            socket = null
            val pendingFrames = pending.values.toList()
            pending.clear()
            current to pendingFrames
        }
        current?.cancel()
        val error = IOException("the boot network passthrough is closed")
        for (frame in pendingFrames) {
            frame.completeExceptionally(error)
        }
        pinnedClient.connectionPool.evictAll()
        directClient.connectionPool.evictAll()
    }

    /** Strict status decode: anything but the boot role's answer means no boot network. */
    private fun probe(): Boolean {
        val request = Request.Builder()
            .url(statusUrl)
            .header("Accept", "application/json")
            .build()
        return try {
            probeClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return false
                }
                val status = WireJson.json.decodeFromString(NetworkStatus.serializer(), response.body.string())
                status.network == Endpoints.NETWORK_STATUS_REQUIRED_NETWORK &&
                    status.role == Endpoints.NETWORK_ROLE_BOOT
            }
        } catch (error: Exception) {
            logger.log(Level.FINE, "Boot network probe failed: ${error.describe()}")
            false
        }
    }

    private fun direct(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
    ): RelayedResponse {
        val request = try {
            Request.Builder()
                .url(url)
                .headers(directHeaders(headers))
                .method(method, directBody(method, body))
                .build()
        } catch (error: IllegalArgumentException) {
            throw IOException("invalid passthrough request: ${error.describe()}", error)
        }
        return try {
            directClient.newCall(request).execute().use { response ->
                val bytes = response.body.bytes()
                if (bytes.size > MAX_BODY_BYTES) {
                    throw IOException("the direct origin response exceeds $MAX_BODY_BYTES bytes")
                }
                RelayedResponse(
                    status = response.code,
                    headers = response.headers.map { (name, value) -> name to value },
                    body = bytes,
                )
            }
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            throw IOException("the direct origin request failed", error)
        }
    }

    /** The origin derives these from the URL; a forwarded copy could silently change the framing. */
    private fun directHeaders(headers: List<Pair<String, String>>): Headers = Headers.Builder().apply {
        for ((name, value) in headers) {
            val ignored = name.equals("Host", ignoreCase = true) || name.equals("Content-Length", ignoreCase = true)
            if (!ignored) {
                addUnsafeNonAscii(name, value)
            }
        }
    }.build()

    private fun directBody(method: String, body: ByteArray?): RequestBody? = when {
        body != null -> body.toRequestBody()
        method in METHODS_WITH_BODY -> ByteArray(0).toRequestBody()
        else -> null
    }

    private fun newSocketLocked(): WebSocket {
        val request = Request.Builder()
            .url(passthroughUrl)
            .build()
        val next = try {
            pinnedClient.newWebSocket(request, RelayListener())
        } catch (error: IllegalArgumentException) {
            throw IOException("invalid boot network passthrough URL", error)
        }
        socket = next
        return next
    }

    private fun decode(id: Int, response: PassthroughResponse): RelayedResponse {
        if (response.id != id) {
            throw IOException("the boot network answered request ${response.id}, expected $id")
        }
        val headers = response.headers.map { pair ->
            if (pair.size != HEADER_PAIR_SIZE) {
                throw IOException("the boot network sent a malformed header pair")
            }
            pair[0] to pair[1]
        }
        if (response.bodyBase64.length > MAX_BASE64_CHARS) {
            throw IOException("the passthrough response body exceeds $MAX_BODY_BYTES bytes")
        }
        val body = try {
            Base64.getDecoder().decode(response.bodyBase64)
        } catch (error: IllegalArgumentException) {
            throw IOException("the boot network sent a malformed response body", error)
        }
        if (body.size > MAX_BODY_BYTES) {
            throw IOException("the passthrough response body exceeds $MAX_BODY_BYTES bytes")
        }
        return RelayedResponse(response.status, headers, body)
    }

    /** Fails every frame still waiting on a socket that can no longer answer. */
    private fun drop(webSocket: WebSocket, error: IOException) {
        val failed = synchronized(lock) {
            if (socket !== webSocket) {
                null
            } else {
                socket = null
                val frames = pending.values.toList()
                pending.clear()
                frames
            }
        } ?: return
        webSocket.cancel()
        for (frame in failed) {
            frame.completeExceptionally(error)
        }
    }

    private inner class RelayListener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val response = try {
                WireJson.json.decodeFromString(PassthroughResponse.serializer(), text)
            } catch (error: Exception) {
                drop(webSocket, IOException("malformed boot network passthrough response", error))
                return
            }
            pending.remove(response.id)?.complete(response)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(WEBSOCKET_NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            drop(webSocket, IOException("the boot network passthrough was closed"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            drop(webSocket, IOException("the boot network passthrough failed", t))
        }
    }

    private companion object {
        const val PROBE_TTL_NANOS = 30_000_000_000L
        const val PROBE_CONNECT_TIMEOUT_SECONDS = 2L
        const val PROBE_CALL_TIMEOUT_SECONDS = 3L
        const val DIRECT_CALL_TIMEOUT_SECONDS = 30L
        const val REQUEST_TIMEOUT_SECONDS = 30L
        const val WEBSOCKET_NORMAL_CLOSURE = 1000
        const val HEADER_PAIR_SIZE = 2

        /** The boot network rejects WebSocket messages above 8 MiB; a 5 MiB body stays below that. */
        const val MAX_BODY_BYTES = 5 * 1024 * 1024
        const val MAX_BASE64_CHARS = (MAX_BODY_BYTES + 2) / 3 * 4
        const val MAX_MESSAGE_BYTES = 8 * 1024 * 1024

        val METHODS_WITH_BODY = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT", "QUERY")
    }
}

private fun buildPinnedClient(certificate: X509Certificate): OkHttpClient {
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("bootnetwork", certificate)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(store)
    }
    val trustManager = trust.trustManagers.filterIsInstance<X509TrustManager>().first()
    val context = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    return OkHttpClient.Builder()
        .sslSocketFactory(context.socketFactory, trustManager)
        .hostnameVerifier { _, _ -> true }
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
}

private fun parseCertificate(certificatePem: String): X509Certificate {
    val block = CERTIFICATE_BLOCK.find(certificatePem)
        ?: throw RpcException(ErrorCode.INTERNAL, "the boot network certificate is missing")
    return try {
        val der = Base64.getMimeDecoder().decode(block.groupValues[1])
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    } catch (error: Exception) {
        throw RpcException(ErrorCode.INTERNAL, "the boot network certificate is not a valid X.509 certificate", error)
    }
}

private val CERTIFICATE_BLOCK = Regex("""-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\s]+)-----END CERTIFICATE-----""")
private val logger = Logger.getLogger(BootNetworkPassthrough::class.java.name)
