package app.tekit.mitm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import okhttp3.Call
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/** How clients reach the server: an HTTP CONNECT proxy, or a transparently redirected TCP port. */
enum class MitmMode {
    CONNECT,
    TRANSPARENT,
}

/**
 * Local MITM server. In [MitmMode.CONNECT] it is the HTTP proxy the VPN core sends diverted
 * domains to. In [MitmMode.TRANSPARENT] it is the target of an external redirect and derives the
 * destination from the TLS SNI or the HTTP Host header. Both modes share routing and TLS
 * termination: the certificate is chosen by SNI, ALPN is forced to http/1.1, and requests are
 * matched against [routes].
 */
class MitmServer @JvmOverloads constructor(
    private val routes: RouteTable,
    private val certs: List<CertEntry>,
    private val defaultCert: CertSource? = null,
    private val mode: MitmMode = MitmMode.CONNECT,
    private val upstream: OkHttpClient = productionClient(),
    private val relay: MitmRelay? = null,
) : Closeable {
    private sealed interface State {
        data object New : State
        class Running(val listeners: List<ServerSocket>, val hasIpv6: Boolean) : State
        data object Closed : State
    }

    private val tls: SSLSocketFactory = createTls()
    private var state: State = State.New
    private val clients = mutableSetOf<Client>()
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "tekit-mitm-client").apply { isDaemon = true }
    }

    private fun createTls(): SSLSocketFactory {
        if (certs.isEmpty() && defaultCert == null) {
            throw RpcException(ErrorCode.BAD_REQUEST, "MITM has no certificate")
        }
        return tlsSocketFactory(certs, defaultCert ?: certs.first().source)
    }

    /** Binds an ephemeral loopback port, starts serving and returns the port. */
    @Synchronized
    fun start(): Int {
        check(state == State.New) { "MITM server has already been started or closed" }
        try {
            val ipv4 = try {
                ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            } catch (error: IOException) {
                throw RpcException(ErrorCode.IO_ERROR, "Could not bind the MITM server", error)
            }
            val ipv6 = bindIpv6(ipv4.localPort)
            val listeners = listOfNotNull(ipv4, ipv6)
            state = State.Running(listeners, ipv6 != null)
            for (listener in listeners) {
                thread(name = "tekit-mitm-accept", isDaemon = true) { accept(listener) }
            }
            return ipv4.localPort
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    /** True when the server also accepts `::1`, so ip6tables redirects work. */
    fun hasIpv6(): Boolean = (state as? State.Running)?.hasIpv6 == true

    private fun bindIpv6(port: Int): ServerSocket? {
        val socket = ServerSocket()
        return try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("::1"), port), 50)
            socket
        } catch (error: IOException) {
            logger.log(Level.FINE, "IPv6 loopback listener unavailable; ip6tables will not redirect", error)
            try {
                socket.close()
            } catch (closeError: IOException) {
                logger.log(Level.FINEST, "Could not close the unused IPv6 listener", closeError)
            }
            null
        }
    }

    override fun close() {
        val (listeners, liveClients) = synchronized(this) {
            if (state == State.Closed) return
            val listeners = (state as? State.Running)?.listeners.orEmpty()
            state = State.Closed
            listeners to clients.toList()
        }
        listeners.forEach { it.release() }
        liveClients.forEach(Client::abort)
        workers.shutdownNow()
        upstream.connectionPool.evictAll()
    }

    private fun accept(listener: ServerSocket) {
        while (true) {
            val socket = try {
                listener.accept()
            } catch (error: IOException) {
                if (!listener.isClosed) {
                    logger.log(Level.WARNING, "MITM accept failed", error)
                    close()
                }
                return
            }
            val client = Client(socket)
            synchronized(this) {
                if (state == State.Closed) {
                    client.close()
                    return
                }
                clients.add(client)
                workers.execute { serveClient(client, socket) }
            }
        }
    }

    private fun serveClient(client: Client, socket: Socket) {
        try {
            when (mode) {
                MitmMode.CONNECT -> serveConnect(client, socket)
                MitmMode.TRANSPARENT -> serveTransparent(client, socket)
            }
        } catch (error: IOException) {
            logger.log(Level.FINE, "MITM connection ended", error)
        } catch (error: RpcException) {
            logger.log(Level.FINE, "MITM request rejected: ${error.message}")
        } finally {
            client.close()
            synchronized(this) { clients.remove(client) }
        }
    }

    private fun serveConnect(client: Client, socket: Socket) {
        val input = socket.getInputStream()
        val output = BufferedOutputStream(socket.getOutputStream())
        val target = acceptConnect(HttpReader(input), output) ?: return
        val firstByte = input.read()
        if (firstByte == -1) return
        if (firstByte == TLS_HANDSHAKE) {
            val secure = startTls(client, socket, byteArrayOf(firstByte.toByte())) ?: return
            val reader = HttpReader(BufferedInputStream(secure.getInputStream()))
            val writer = BufferedOutputStream(secure.getOutputStream())
            serveHttp(client, reader, writer, "https", target = null, sni = secure.session.sniHost())
        } else {
            val replay = PushbackInputStream(BufferedInputStream(input)).apply { unread(firstByte) }
            serveHttp(client, HttpReader(replay), output, "http", target, sni = null)
        }
    }

    private fun serveTransparent(client: Client, socket: Socket) {
        val input = socket.getInputStream()
        val output = BufferedOutputStream(socket.getOutputStream())
        val firstByte = input.read()
        if (firstByte == -1) return
        if (firstByte == TLS_HANDSHAKE) {
            val hello = readClientHello(input, firstByte)
            val secure = startTls(client, socket, hello.records) ?: return
            val reader = HttpReader(BufferedInputStream(secure.getInputStream()))
            val writer = BufferedOutputStream(secure.getOutputStream())
            serveHttp(client, reader, writer, "https", target = null, sni = hello.sni)
        } else {
            val replay = PushbackInputStream(BufferedInputStream(input)).apply { unread(firstByte) }
            serveHttp(client, HttpReader(replay), output, "http", target = null, sni = null)
        }
    }

    private fun startTls(client: Client, socket: Socket, prefix: ByteArray): SSLSocket? {
        val secure = client.layerTls(tls, prefix) ?: return null
        secure.useClientMode = false
        try {
            secure.sslParameters = secure.sslParameters.apply {
                applicationProtocols = arrayOf("http/1.1")
            }
        } catch (_: NoSuchMethodError) {
            // Android 9's SSLParameters has no ALPN setter. The server then advertises no
            // protocol, so HTTP clients fall back to HTTP/1.1, which is what this proxy speaks.
        }
        secure.startHandshake()
        return secure
    }

    private fun acceptConnect(input: HttpReader, output: OutputStream): String? {
        val target = try {
            val head = input.readHead() ?: return null
            if (head.method == "CONNECT") {
                origin("http", head.target, requirePort = true)
                head.target
            } else {
                null
            }
        } catch (error: RpcException) {
            logger.fine(error.message)
            null
        }
        if (target == null) {
            output.writeResponse(MitmResponse(405, listOf("Allow" to "CONNECT"), emptyBody), "", close = true)
            return null
        }
        output.writeHead(200, "Connection Established", emptyList(), close = false)
        return target
    }

    private fun serveHttp(
        client: Client,
        reader: HttpReader,
        output: OutputStream,
        scheme: String,
        target: String?,
        sni: String?,
    ) {
        while (true) {
            val exchange = try {
                val head = reader.readHead() ?: return
                val hosts = head.headers.values("Host")
                if (hosts.size > 1) badRequest("Multiple Host headers")
                val host = sni ?: hosts.firstOrNull() ?: target ?: badRequest("Request has no destination")
                val destination = origin(scheme, host)
                if (!head.target.startsWith('/') || head.target.any { it.code <= 32 || it.code == 127 || it == '#' }) {
                    badRequest("Invalid request target")
                }
                val body = reader.readBody(head.headers, output)
                val request = MitmRequest(scheme, head.method, destination.host, head.target, head.headers, body)
                Exchange(request, destination, head.close)
            } catch (error: RpcException) {
                logger.fine(error.message)
                output.writeResponse(textResponse(400, "Bad Request"), "", close = true)
                return
            }
            respond(client, exchange, output)
            if (exchange.close) return
        }
    }

    private fun respond(client: Client, exchange: Exchange, output: OutputStream) {
        val (request, destination, close) = exchange
        val path = request.target.substringBefore('?')
        if (request.headers.values("Upgrade").isNotEmpty()) {
            logRequest(request, path, "unsupported upgrade")
            output.writeResponse(textResponse(502, "Bad Gateway: Upgrade is not supported"), request.method, close)
            return
        }
        val action = routes.match(request.host, request.target)
        val (name, response) = when (action) {
            is RouteAction.Mock -> "mock" to textResponse(action.status, action.body, action.contentType)
            RouteAction.Reject -> "reject" to textResponse(403, "Forbidden")
            is RouteAction.Handler -> {
                val handled = try {
                    action.handle(request)
                } catch (error: Exception) {
                    logger.log(Level.WARNING, "MITM handler ${action.name} failed", error)
                    MitmResponse(500, emptyList(), emptyBody)
                }
                (if (handled == null) "${action.name} -> passthrough" else action.name) to handled
            }
            is RouteAction.Rewrite -> action.name to bufferedRewrite(action, client, request, destination, path)
            RouteAction.Passthrough -> "passthrough" to null
        }
        logRequest(request, path, name)
        if (response == null) {
            val relayed = relayedResponse(request, destination, path)
            if (relayed != null) {
                output.writeResponse(relayed, request.method, close)
            } else {
                forward(client, output, request, destination, close)
            }
            return
        }
        output.writeResponse(response, request.method, close)
    }

    /**
     * Answers through the boot network when a relay is configured and the request targets the MDM
     * host. Null means there is no boot network and the caller forwards directly; once a boot
     * network was detected a relay failure is answered locally and never falls back to the origin.
     */
    private fun relayedResponse(request: MitmRequest, destination: HttpUrl, path: String): MitmResponse? {
        val activeRelay = relay ?: return null
        if (!request.host.equals(Endpoints.NETWORK_HOST, ignoreCase = true)) {
            return null
        }
        val body = if (request.body.isNotEmpty() || request.method in requiresBody) request.body else null
        val url = destination.toString().removeSuffix("/") + request.target
        return try {
            val relayed = activeRelay.relay(request.method, url, request.headers.endToEnd(), body)
            if (relayed != null) {
                logRequest(request, path, "relay")
            }
            relayed
        } catch (error: Exception) {
            logger.log(Level.WARNING, "MITM relay ${request.host}${request.target} failed", error)
            val reason = error.message ?: error.javaClass.simpleName
            textResponse(502, "Bad Gateway: $reason")
        }
    }

    /**
     * Executes the origin request for a [RouteAction.Rewrite] and applies the rewrite. The origin
     * answer is buffered because a rewrite needs the complete body.
     */
    private fun bufferedRewrite(
        action: RouteAction.Rewrite,
        client: Client,
        request: MitmRequest,
        destination: HttpUrl,
        path: String,
    ): MitmResponse {
        val origin = try {
            bufferedOrigin(client, request, destination, path)
        } catch (error: Exception) {
            logger.log(Level.WARNING, "MITM rewrite ${action.name} upstream failed", error)
            val reason = error.message ?: error.javaClass.simpleName
            return textResponse(502, "Bad Gateway: $reason")
        }
        val rewritten = try {
            action.rewrite(request, origin)
        } catch (error: Exception) {
            logger.log(Level.WARNING, "MITM rewrite ${action.name} failed", error)
            null
        }
        return rewritten ?: MitmResponse(origin.status, origin.headers, origin.body)
    }

    private fun bufferedOrigin(
        client: Client,
        request: MitmRequest,
        destination: HttpUrl,
        path: String,
    ): OriginResponse {
        val relayed = relayedResponse(request, destination, path)
        if (relayed != null) {
            val body = ByteArrayOutputStream().also { relayed.writeBodyTo(it) }.toByteArray()
            return OriginResponse(relayed.status, relayed.headers, body)
        }
        val call = upstream.newCall(upstreamRequest(request, destination))
        if (!client.attach(call)) throw IOException("the MITM client is closed")
        try {
            return call.execute().use { response ->
                val body = if (hasResponseBody(request.method, response.code)) {
                    response.body.bytes()
                } else {
                    emptyBody
                }
                OriginResponse(
                    status = response.code,
                    headers = response.headers.map { field -> field.first to field.second },
                    body = body,
                )
            }
        } finally {
            client.detach()
        }
    }

    private fun forward(
        client: Client,
        output: OutputStream,
        request: MitmRequest,
        destination: HttpUrl,
        close: Boolean,
    ) {
        val call = try {
            upstream.newCall(upstreamRequest(request, destination))
        } catch (error: IllegalArgumentException) {
            upstreamFailed(request, output, close, error)
            return
        }
        if (!client.attach(call)) return
        try {
            val response = try {
                call.execute()
            } catch (error: Exception) {
                upstreamFailed(request, output, close, error)
                return
            }
            response.use {
                val hasBody = hasResponseBody(request.method, it.code)
                val headers = it.headers.map { field -> field.first to field.second }.endToEnd()
                val framed = when {
                    hasBody -> headers.withoutLength() + ("Transfer-Encoding" to "chunked")
                    it.code in 100..199 || it.code == 204 -> headers.withoutLength()
                    else -> headers
                }
                output.writeHead(it.code, it.message, framed, close)
                if (hasBody) output.writeChunks(it.body.byteStream())
            }
        } finally {
            client.detach()
        }
    }

    private fun upstreamRequest(request: MitmRequest, destination: HttpUrl): Request {
        val headers = Headers.Builder()
        for ((name, value) in request.headers.endToEnd()) {
            if (!name.equals("Host", ignoreCase = true) && !name.equals("Content-Length", ignoreCase = true)) {
                headers.addUnsafeNonAscii(name, value)
            }
        }
        val body = if (request.body.isNotEmpty() || request.method in requiresBody) request.body.toRequestBody() else null
        return Request.Builder()
            .url(destination.toString().removeSuffix("/") + request.target)
            .headers(headers.build())
            .method(request.method, body)
            .build()
    }

    private fun upstreamFailed(request: MitmRequest, output: OutputStream, close: Boolean, error: Exception) {
        logger.log(Level.WARNING, "MITM upstream ${request.host}${request.target} failed", error)
        val reason = error.message ?: error.javaClass.simpleName
        output.writeResponse(textResponse(502, "Bad Gateway: $reason"), request.method, close)
    }

    private data class Exchange(val request: MitmRequest, val destination: HttpUrl, val close: Boolean)

    private class Client(private val transport: Socket) : Closeable {
        private var socket: Socket? = transport
        private var call: Call? = null

        @Synchronized
        fun layerTls(factory: SSLSocketFactory, prefix: ByteArray): SSLSocket? {
            val raw = socket ?: return null
            return factory.layer(raw, prefix).also { socket = it }
        }

        @Synchronized
        fun attach(next: Call): Boolean {
            if (socket == null) return false
            call = next
            return true
        }

        @Synchronized
        fun detach() {
            call = null
        }

        fun abort() {
            // A TLS close alert can wait behind a blocked application write.
            try {
                if (!transport.isClosed && !transport.isOutputShutdown) transport.shutdownOutput()
            } catch (error: IOException) {
                logger.log(Level.FINE, "Could not shut down MITM socket output", error)
            }
            close()
        }

        @Synchronized
        override fun close() {
            val ownedSocket = socket ?: return
            socket = null
            call?.cancel()
            call = null
            ownedSocket.release()
        }
    }
}

private val logger = Logger.getLogger(MitmServer::class.java.name)
private val emptyBody = ByteArray(0)
private val requiresBody = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT", "QUERY")
private const val TLS_HANDSHAKE = 0x16

private class OriginStatus(val code: Int)

private fun productionClient(): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val status = chain.call().tag(OriginStatus::class.java)
        if (status == null) response else response.newBuilder().code(status.code).build()
    }
    .addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code == 421 || response.code == 503) {
            // OkHttp can repeat these responses even when retryOnConnectionFailure is disabled.
            chain.call().tag(OriginStatus::class.java) { OriginStatus(response.code) }
            response.newBuilder().code(500).build()
        } else {
            response
        }
    }
    .build()

private fun logRequest(request: MitmRequest, path: String, action: String) {
    logger.info("${request.scheme} ${request.method} ${request.host} $path -> $action")
}

private fun Closeable.release() {
    try {
        close()
    } catch (error: IOException) {
        logger.log(Level.FINE, "Could not close MITM socket", error)
    }
}
