package app.tekit.mitm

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
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * Local HTTP CONNECT proxy on 127.0.0.1 that the VPN core sends diverted domains to. It
 * terminates TLS with the certificate chosen by SNI, applies [routes] per request and forwards
 * passthrough traffic to the origin.
 */
class MitmServer @JvmOverloads constructor(
    private val routes: RouteTable,
    private val certs: List<CertEntry>,
    private val defaultCert: String,
    private val upstream: OkHttpClient = productionClient(),
) : Closeable {
    private sealed interface State {
        data object New : State
        class Running(val listener: ServerSocket) : State
        data object Closed : State
    }

    private var state: State = State.New
    private val clients = mutableSetOf<Client>()
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "tekit-mitm-client").apply { isDaemon = true }
    }

    /** Binds an ephemeral loopback port, starts serving and returns the port. */
    @Synchronized
    fun start(): Int {
        check(state == State.New) { "MITM server has already been started or closed" }
        try {
            val tls = tlsSocketFactory(certs, defaultCert)
            val listener = try {
                ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            } catch (error: IOException) {
                throw RpcException(ErrorCode.IO_ERROR, "Could not bind the MITM server", error)
            }
            state = State.Running(listener)
            thread(name = "tekit-mitm-accept", isDaemon = true) { accept(listener, tls) }
            return listener.localPort
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    override fun close() {
        val (listener, liveClients) = synchronized(this) {
            if (state == State.Closed) return
            val listener = (state as? State.Running)?.listener
            state = State.Closed
            listener to clients.toList()
        }
        listener?.release()
        liveClients.forEach(Client::abort)
        workers.shutdownNow()
        upstream.connectionPool.evictAll()
    }

    private fun accept(listener: ServerSocket, tls: SSLSocketFactory) {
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
                workers.execute { serveClient(client, socket, tls) }
            }
        }
    }

    private fun serveClient(client: Client, socket: Socket, tls: SSLSocketFactory) {
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            // Read the CONNECT head without prefetching tunnel bytes from the socket.
            val connectTarget = acceptConnect(HttpReader(input), output) ?: return
            when (val firstByte = input.read()) {
                -1 -> return
                0x16 -> {
                    val secure = client.layerTls(tls, firstByte) ?: return
                    secure.useClientMode = false
                    secure.sslParameters = secure.sslParameters.apply {
                        applicationProtocols = arrayOf("http/1.1")
                    }
                    secure.startHandshake()
                    val reader = HttpReader(BufferedInputStream(secure.getInputStream()))
                    val writer = BufferedOutputStream(secure.getOutputStream())
                    serveHttp(client, reader, writer, "https", connectTarget, secure.session.sniHost())
                }
                else -> {
                    val replay = PushbackInputStream(BufferedInputStream(input)).apply { unread(firstByte) }
                    serveHttp(client, HttpReader(replay), BufferedOutputStream(output), "http", connectTarget, null)
                }
            }
        } catch (error: IOException) {
            logger.log(Level.FINE, "MITM connection ended", error)
        } finally {
            client.close()
            synchronized(this) { clients.remove(client) }
        }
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
        connectTarget: String,
        sni: String?,
    ) {
        while (true) {
            val exchange = try {
                val head = reader.readHead() ?: return
                val hosts = head.headers.values("Host")
                if (hosts.size > 1) badRequest("Multiple Host headers")
                val destination = origin(scheme, sni ?: hosts.firstOrNull() ?: connectTarget)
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
        val name = when (action) {
            is RouteAction.Mock -> "mock"
            RouteAction.Reject -> "reject"
            is RouteAction.Handler -> action.name
            RouteAction.Passthrough -> "passthrough"
        }
        logRequest(request, path, name)
        val response = when (action) {
            is RouteAction.Mock -> textResponse(action.status, action.body, action.contentType)
            RouteAction.Reject -> textResponse(403, "Forbidden")
            is RouteAction.Handler -> try {
                action.handle(request)
            } catch (error: Exception) {
                logger.log(Level.WARNING, "MITM handler ${action.name} failed", error)
                MitmResponse(500, emptyList(), emptyBody)
            }
            RouteAction.Passthrough -> {
                forward(client, request, destination, output, close)
                return
            }
        }
        output.writeResponse(response, request.method, close)
    }

    private fun forward(
        client: Client,
        request: MitmRequest,
        destination: HttpUrl,
        output: OutputStream,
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
        fun layerTls(factory: SSLSocketFactory, firstByte: Int): SSLSocket? {
            val raw = socket ?: return null
            return factory.layer(raw, firstByte).also { socket = it }
        }

        @Synchronized
        fun attach(call: Call): Boolean {
            if (socket == null) return false
            this.call = call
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

private fun textResponse(status: Int, body: String, contentType: String = "text/plain; charset=utf-8"): MitmResponse =
    MitmResponse(status, listOf("Content-Type" to contentType), body.toByteArray())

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
