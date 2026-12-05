package app.tekit.mitm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.PassthroughResponse
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.thread

/**
 * Loopback listener for the App's own MDM requests. Every connection carries exactly one
 * `POST Endpoints.PASSTHROUGH_PATH` frame protected by the per-session token; [handler] applies
 * the network policy and its answer is written back as a `PassthroughResponse` JSON body.
 */
class LocalPassthroughServer(
    private val handler: (PassthroughRequest) -> PassthroughResponse,
    private val token: String,
) : Closeable {
    private val lock = Any()
    private var listener: ServerSocket? = null
    private var closed = false

    /** Binds an ephemeral loopback port, starts accepting and returns the port. */
    fun start(): Int = synchronized(lock) {
        check(!closed && listener == null) { "the passthrough listener has already been started or closed" }
        val socket = try {
            ServerSocket(0, ACCEPT_BACKLOG, InetAddress.getByName(LOOPBACK))
        } catch (error: IOException) {
            throw IOException("could not bind the passthrough listener", error)
        }
        listener = socket
        thread(name = "tekit-passthrough-accept", isDaemon = true) { accept(socket) }
        socket.localPort
    }

    override fun close() {
        val current = synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            val current = listener
            listener = null
            current
        }
        try {
            current?.close()
        } catch (error: IOException) {
            logger.log(Level.FINE, "Could not close the passthrough listener", error)
        }
    }

    private fun accept(listener: ServerSocket) {
        while (true) {
            val client = try {
                listener.accept()
            } catch (error: IOException) {
                if (!listener.isClosed) {
                    logger.log(Level.WARNING, "Passthrough listener accept failed", error)
                    close()
                }
                return
            }
            thread(name = "tekit-passthrough-client", isDaemon = true) { serve(client) }
        }
    }

    private fun serve(client: Socket) {
        client.use {
            try {
                it.soTimeout = CLIENT_TIMEOUT_MILLIS
                val input = BufferedInputStream(it.getInputStream())
                val output = BufferedOutputStream(it.getOutputStream())
                handle(HttpReader(input), output)
            } catch (error: IOException) {
                logger.log(Level.FINE, "Passthrough connection ended", error)
            }
        }
    }

    private fun handle(reader: HttpReader, output: OutputStream) {
        val head = try {
            reader.readHead() ?: return
        } catch (error: RpcException) {
            logger.fine(error.message)
            respond(output, textResponse(400, "Bad Request"), "POST")
            return
        }
        if (head.method != "POST") {
            respond(output, textResponse(405, "Method Not Allowed"), head.method)
            return
        }
        if (head.target.substringBefore('?') != Endpoints.PASSTHROUGH_PATH) {
            respond(output, textResponse(404, "Not Found"), head.method)
            return
        }
        if (head.headers.values(Endpoints.PASSTHROUGH_TOKEN_HEADER).singleOrNull() != token) {
            respond(output, textResponse(401, "Unauthorized"), head.method)
            return
        }
        val declaredLength = head.headers.values("Content-Length").singleOrNull()?.toIntOrNull()
        if (declaredLength != null && declaredLength > MAX_FRAME_BYTES) {
            respond(output, textResponse(400, "Bad Request: the passthrough frame is too large"), head.method)
            return
        }
        val body = try {
            reader.readBody(head.headers, output)
        } catch (error: RpcException) {
            logger.fine(error.message)
            respond(output, textResponse(400, "Bad Request"), head.method)
            return
        }
        if (body.size > MAX_FRAME_BYTES) {
            respond(output, textResponse(400, "Bad Request: the passthrough frame is too large"), head.method)
            return
        }
        val request = try {
            WireJson.json.decodeFromString(PassthroughRequest.serializer(), body.toString(Charsets.UTF_8))
        } catch (error: IllegalArgumentException) {
            respond(output, textResponse(400, "Bad Request: ${error.describe()}"), head.method)
            return
        }
        val response = try {
            handler(request)
        } catch (error: IOException) {
            val reason = error.describe()
            respond(output, textResponse(502, "Bad Gateway: $reason"), head.method)
            return
        } catch (error: Exception) {
            logger.log(Level.WARNING, "Passthrough handler failed", error)
            respond(output, textResponse(500, "Internal Server Error"), head.method)
            return
        }
        val text = WireJson.json.encodeToString(PassthroughResponse.serializer(), response)
        val answer = MitmResponse(200, listOf("Content-Type" to JSON_TYPE), text.toByteArray())
        respond(output, answer, head.method)
    }

    private fun respond(output: OutputStream, response: MitmResponse, method: String) {
        try {
            output.writeResponse(response, method, close = true)
        } catch (error: IOException) {
            logger.log(Level.FINE, "Could not answer the passthrough client", error)
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val ACCEPT_BACKLOG = 50
        const val CLIENT_TIMEOUT_MILLIS = 60_000
        const val JSON_TYPE = "application/json"

        /** The handler relays whole bodies; the boot network message cap bounds them. */
        const val MAX_FRAME_BYTES = 5 * 1024 * 1024
    }
}

private val logger = Logger.getLogger(LocalPassthroughServer::class.java.name)
