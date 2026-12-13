package app.tekit.rewriter

import app.tekit.protocol.describe
import app.tekit.rewriter.rules.RouteAction
import app.tekit.rewriter.rules.RuleTable
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okio.Buffer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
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
import java.util.concurrent.RejectedExecutionException
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/** How clients reach the server: an HTTP CONNECT proxy, or a transparently redirected TCP port. */
enum class RewriterMode {
    CONNECT,
    TRANSPARENT,
}

/**
 * The local rewriter: a CONNECT or transparent proxy that terminates TLS with [Certificates] and
 * answers the routes in [rules], forwarding everything else to the origin.
 *
 * In [RewriterMode.CONNECT] the CONNECT authority is the destination. In [RewriterMode.TRANSPARENT]
 * the destination is the ClientHello SNI (TLS) or the Host header (plain HTTP). The policy snapshot
 * is read per request, so a settings change needs no restart.
 */
class RewriterServer(
    private val policy: () -> RewriterPolicy,
    private val rules: RuleTable,
    certificates: Certificates,
    private val mode: RewriterMode = RewriterMode.CONNECT,
    private val upstream: OkHttpClient = upstreamClient(),
) : Closeable {
    private sealed interface State {
        data object New : State
        class Running(val listeners: List<ServerSocket>, val hasIpv6: Boolean) : State
        data object Closed : State
    }

    private val tls: SSLSocketFactory = certificates.socketFactory()
    private var state: State = State.New
    private val clients = mutableSetOf<Client>()
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "tekit-rewriter-client").apply { isDaemon = true }
    }

    /** The local-admin window the built-in routes share with this server. */
    val localAdmin: LocalAdmin get() = rules.localAdmin

    /** True while the local-admin routes are served, either from the window or the policy flag. */
    val localAdminActive: Boolean get() = rules.localAdmin.active || policy().localAdmin

    /** Starts the five-minute local-admin window. */
    fun activateLocalAdmin() {
        rules.localAdmin.activate()
    }

    /**
     * Binds an ephemeral IPv4 loopback port, then tries the same port on IPv6. IPv6 is optional:
     * without it the server keeps serving IPv4 only. Returns the port for the VPN core.
     */
    @Synchronized
    fun start(): Int {
        check(state is State.New) { "Rewriter server has already been started or closed" }
        try {
            val ipv4 = try {
                ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
            } catch (error: IOException) {
                throw IOException("Could not bind the rewriter server", error)
            }
            val ipv6 = bindIpv6(ipv4.localPort)
            val listeners = listOfNotNull(ipv4, ipv6)
            state = State.Running(listeners, ipv6 != null)
            for (listener in listeners) {
                thread(name = "tekit-rewriter-accept", isDaemon = true) { accept(listener) }
            }
            return ipv4.localPort
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    /** True when the server also accepts `::1`, so ip6tables redirects work. */
    fun hasIpv6(): Boolean = (state as? State.Running)?.hasIpv6 == true

    override fun close() {
        val listeners: List<ServerSocket>
        val liveClients: List<Client>
        synchronized(this) {
            if (state is State.Closed) return
            listeners = (state as? State.Running)?.listeners.orEmpty()
            state = State.Closed
            liveClients = clients.toList()
        }
        listeners.forEach { it.release() }
        liveClients.forEach(Client::abort)
        workers.shutdownNow()
        upstream.connectionPool.evictAll()
    }

    private fun bindIpv6(port: Int): ServerSocket? {
        val socket = ServerSocket()
        return try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("::1"), port), BACKLOG)
            socket
        } catch (error: IOException) {
            logger.log(Level.FINE, "Rewriter IPv6 loopback listener unavailable", error)
            socket.release()
            null
        }
    }

    private fun accept(listener: ServerSocket) {
        while (true) {
            val socket = try {
                listener.accept()
            } catch (error: IOException) {
                if (!listener.isClosed) {
                    logger.log(Level.WARNING, "Rewriter accept failed", error)
                    close()
                }
                return
            }
            val client = Client(socket)
            synchronized(this) {
                if (state is State.Closed) {
                    client.close()
                    return
                }
                clients.add(client)
                try {
                    workers.execute { serveClient(client, socket) }
                } catch (_: RejectedExecutionException) {
                    clients.remove(client)
                    client.close()
                }
            }
        }
    }

    private fun serveClient(client: Client, socket: Socket) {
        try {
            when (mode) {
                RewriterMode.CONNECT -> serveConnect(client, socket)
                RewriterMode.TRANSPARENT -> serveTransparent(client, socket)
            }
        } catch (error: IOException) {
            logger.log(Level.FINE, "Rewriter connection ended", error)
        } catch (error: RewriterException) {
            logger.log(Level.FINE, "Rewriter request rejected: ${error.describe()}")
        } catch (error: Exception) {
            logger.log(Level.WARNING, "Rewriter connection failed", error)
        } finally {
            client.close()
            synchronized(this) { clients.remove(client) }
        }
    }

    private fun serveConnect(client: Client, socket: Socket) {
        val input = socket.getInputStream()
        val output = BufferedOutputStream(socket.getOutputStream())
        val head = try {
            HttpReader(input).readHead()
        } catch (error: RewriterException) {
            output.writeResponse(error.httpResponse(), "GET", close = true)
            return
        }
        if (head == null) {
            output.writeResponse(textResponse(400, "Bad Request: incomplete request"), "GET", close = true)
            return
        }
        val destination = try {
            if (head.method != "CONNECT") badRequest("Expected CONNECT")
            origin("http", head.target, requirePort = true)
        } catch (error: RewriterException) {
            output.writeResponse(error.httpResponse(), "GET", close = true)
            return
        }
        output.writeHead(200, "Connection Established", emptyList(), close = false)
        val firstByte = input.read()
        if (firstByte == -1) return
        if (firstByte == TLS_HANDSHAKE) {
            val secure = client.layerTls(tls, byteArrayOf(firstByte.toByte())) ?: return
            secure.startServerHandshake()
            serveHttp(
                client,
                HttpReader(BufferedInputStream(secure.inputStream)),
                BufferedOutputStream(secure.outputStream),
                scheme = "https",
                fixedDestination = destination.newBuilder().scheme("https").build(),
            )
        } else {
            val replay = PushbackInputStream(BufferedInputStream(input)).apply { unread(firstByte) }
            serveHttp(client, HttpReader(replay), output, scheme = "http", fixedDestination = destination)
        }
    }

    private fun serveTransparent(client: Client, socket: Socket) {
        val input = socket.getInputStream()
        val output = BufferedOutputStream(socket.getOutputStream())
        val firstByte = input.read()
        if (firstByte == -1) return
        if (firstByte == TLS_HANDSHAKE) {
            val hello = readClientHello(input, firstByte)
            val secure = client.layerTls(tls, hello.records) ?: return
            secure.startServerHandshake()
            val destination = hello.sni?.let { origin("https", it) }
            serveHttp(
                client,
                HttpReader(BufferedInputStream(secure.inputStream)),
                BufferedOutputStream(secure.outputStream),
                scheme = "https",
                fixedDestination = destination,
            )
        } else {
            val replay = PushbackInputStream(BufferedInputStream(input)).apply { unread(firstByte) }
            serveHttp(client, HttpReader(replay), output, scheme = "http", fixedDestination = null)
        }
    }

    private fun serveHttp(
        client: Client,
        reader: HttpReader,
        output: OutputStream,
        scheme: String,
        fixedDestination: HttpUrl?,
    ) {
        while (true) {
            val exchange = try {
                val head = reader.readHead() ?: return
                val hostHeaders = head.headers.values("Host")
                if (hostHeaders.size > 1) badRequest("Multiple Host headers")
                val destination = fixedDestination
                    ?: hostHeaders.firstOrNull()?.let { origin(scheme, it) }
                    ?: badRequest("Request has no destination")
                if (!head.target.startsWith('/') ||
                    head.target.any { it.code <= 32 || it.code == 127 || it == '#' }
                ) {
                    badRequest("Invalid request target")
                }
                val body = reader.readBody(head.headers, output)
                Exchange(
                    request = RewriterRequest(head.method, destination.host, head.target, head.headers, body),
                    destination = destination,
                    close = head.close,
                )
            } catch (error: RewriterException) {
                output.writeResponse(error.httpResponse(), "GET", close = true)
                return
            }
            try {
                respond(client, output, exchange)
            } catch (error: RewriterException) {
                output.writeResponse(error.httpResponse(), exchange.request.method, close = true)
                return
            }
            if (exchange.close) return
        }
    }

    private fun respond(client: Client, output: OutputStream, exchange: Exchange) {
        val request = exchange.request
        val path = request.target.substringBefore('?')
        if (request.headers.values("Upgrade").isNotEmpty()) {
            logRequest(request, path, "unsupported upgrade")
            output.writeResponse(
                textResponse(502, "Bad Gateway: Upgrade is not supported"),
                request.method,
                exchange.close,
            )
            return
        }
        when (val action = rules.match(request.host, request.target)) {
            is RouteAction.Mock -> {
                logRequest(request, path, "mock")
                output.writeResponse(
                    RewriterResponse(action.status, listOf("Content-Type" to action.contentType), action.body),
                    request.method,
                    exchange.close,
                )
            }
            RouteAction.Reject -> {
                logRequest(request, path, "reject")
                output.writeResponse(textResponse(403, "Forbidden"), request.method, exchange.close)
            }
            is RouteAction.Handler -> {
                val response = try {
                    action.handle(request)
                } catch (error: Exception) {
                    logger.log(Level.WARNING, "Rewriter handler ${action.name} failed", error)
                    textResponse(500, "Internal Server Error: ${error.describe()}")
                }
                if (response == null) {
                    logRequest(request, path, "${action.name} -> passthrough")
                    forward(client, output, exchange)
                } else {
                    logRequest(request, path, action.name)
                    output.writeResponse(response, request.method, exchange.close)
                }
            }
            is RouteAction.Rewrite -> rewriteOrForward(client, output, exchange, action, path)
            RouteAction.Passthrough -> {
                logRequest(request, path, "passthrough")
                forward(client, output, exchange)
            }
        }
    }

    private fun forward(client: Client, output: OutputStream, exchange: Exchange) {
        val request = exchange.request
        val call = try {
            upstream.newCall(toUpstreamRequest(request, exchange.destination))
        } catch (error: IllegalArgumentException) {
            output.writeGateway(error, request.method, exchange.close)
            return
        }
        if (!client.attach(call)) return
        try {
            val response = try {
                call.execute()
            } catch (error: Exception) {
                output.writeGateway(error, request.method, exchange.close)
                return
            }
            response.use {
                val hasBody = hasResponseBody(request.method, it.code)
                val headers = it.headers.map { field -> field.first to field.second }
                    .endToEnd()
                    .withoutLength()
                val framed = if (hasBody) headers + ("Transfer-Encoding" to "chunked") else headers
                output.writeHead(it.code, reason(it.code), framed, exchange.close)
                if (hasBody) output.writeChunks(it.body.byteStream())
            }
        } finally {
            client.detach()
        }
    }

    /**
     * Buffers the origin answer only up to [HttpLimits.MAX_REWRITE_BODY_BYTES]. A larger answer is
     * streamed unchanged: the already-read prefix is replayed before the rest of the origin body.
     */
    private fun rewriteOrForward(
        client: Client,
        output: OutputStream,
        exchange: Exchange,
        action: RouteAction.Rewrite,
        path: String,
    ) {
        val request = exchange.request
        val call = try {
            upstream.newCall(toUpstreamRequest(request, exchange.destination))
        } catch (error: IllegalArgumentException) {
            output.writeGateway(error, request.method, exchange.close)
            return
        }
        if (!client.attach(call)) return
        try {
            val response = try {
                call.execute()
            } catch (error: Exception) {
                output.writeGateway(error, request.method, exchange.close)
                return
            }
            response.use {
                val source = it.body.source()
                val prefix = Buffer()
                val overflow = readBounded(source, prefix, REWRITE_BODY_LIMIT.toLong())
                val hasBody = hasResponseBody(request.method, it.code)
                if (overflow || !hasBody) {
                    val headers = it.headers.map { field -> field.first to field.second }
                        .endToEnd()
                        .withoutLength()
                    val framed = if (hasBody) headers + ("Transfer-Encoding" to "chunked") else headers
                    output.writeHead(it.code, reason(it.code), framed, exchange.close)
                    if (hasBody) output.writeChunks(prefix.readByteArray(), source.inputStream())
                    return
                }
                val origin = it.toOriginResponse(prefix.readByteArray())
                val rewritten = try {
                    action.rewrite(request, origin)
                } catch (error: Exception) {
                    logger.log(Level.WARNING, "Rewriter ${action.name} failed", error)
                    null
                }
                logRequest(request, path, action.name)
                val answer = rewritten ?: RewriterResponse(origin.status, origin.headers, origin.body)
                output.writeResponse(answer, request.method, exchange.close)
            }
        } finally {
            client.detach()
        }
    }

    private data class Exchange(
        val request: RewriterRequest,
        val destination: HttpUrl,
        val close: Boolean,
    )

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
                logger.log(Level.FINE, "Could not shut down the rewriter socket output", error)
            }
            close()
        }

        @Synchronized
        override fun close() {
            val owned = socket ?: return
            socket = null
            call?.cancel()
            call = null
            owned.release()
        }
    }

    companion object {
        private const val BACKLOG = 50
        private const val TLS_HANDSHAKE = 0x16

        /**
         * The upstream client contract: direct origin (no proxy), no redirects, no connection
         * retries, and 421/503 rewritten to 500 in the network interceptor because OkHttp can
         * repeat those answers even with retries disabled.
         */
        fun upstreamClient(): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (response.code == 421 || response.code == 503) {
                    response.newBuilder().code(500).build()
                } else {
                    response
                }
            }
            .build()
    }
}

private fun OutputStream.writeGateway(error: Throwable, method: String, close: Boolean) {
    logger.log(Level.WARNING, "Rewriter upstream failed", error)
    writeResponse(textResponse(502, "Bad Gateway: ${error.describe()}"), method, close)
}

private fun logRequest(request: RewriterRequest, path: String, action: String) {
    logger.info("${request.method} ${request.host} $path -> $action")
}

private fun Closeable.release() {
    try {
        close()
    } catch (error: IOException) {
        logger.log(Level.FINE, "Could not close the rewriter socket", error)
    }
}

private val logger = Logger.getLogger(RewriterServer::class.java.name)
