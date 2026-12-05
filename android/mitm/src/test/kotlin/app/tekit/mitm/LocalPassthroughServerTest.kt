package app.tekit.mitm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.PassthroughResponse
import app.tekit.protocol.WireJson
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalPassthroughServerTest {
    @Test
    fun answersOneStrictPassthroughFrame() {
        val answer = PassthroughResponse(7, 201, listOf(listOf("X-Origin", "yes")), base64("origin body"))
        LocalPassthroughServer({ request ->
            assertEquals(7, request.id)
            assertEquals("POST", request.method)
            assertEquals("https://api.changyan.com/mdm/x", request.url)
            assertEquals(listOf(listOf("Accept", "application/json")), request.headers)
            assertEquals("payload", String(Base64.getDecoder().decode(request.bodyBase64)))
            answer
        }, TOKEN).use { server ->
            val reply = post(server.start(), Endpoints.PASSTHROUGH_PATH, TOKEN, requestFrame(7, "payload"))
            assertEquals(200, reply.status)
            assertEquals("application/json", reply.contentType)
            assertEquals(answer, WireJson.json.decodeFromString(PassthroughResponse.serializer(), reply.body))
        }
    }

    @Test
    fun rejectsWrongTokenPathAndMethod() {
        LocalPassthroughServer({ request -> PassthroughResponse(request.id, 200, emptyList(), "") }, TOKEN).use { server ->
            val port = server.start()
            assertEquals(401, post(port, Endpoints.PASSTHROUGH_PATH, "wrong", null).status)
            assertEquals(401, post(port, Endpoints.PASSTHROUGH_PATH, null, null).status)
            assertEquals(404, post(port, "/other", TOKEN, null).status)
            assertEquals(405, get(port, Endpoints.PASSTHROUGH_PATH, TOKEN).status)
        }
    }

    @Test
    fun mapsHandlerFailuresToHttpErrors() {
        LocalPassthroughServer({ request ->
            when (request.id) {
                1 -> throw IOException("relay failed")
                else -> throw IllegalStateException("bug")
            }
        }, TOKEN).use { server ->
            val port = server.start()
            val relayed = post(port, Endpoints.PASSTHROUGH_PATH, TOKEN, requestFrame(1, null))
            assertEquals(502, relayed.status)
            assertEquals("Bad Gateway: IOException: relay failed", relayed.body)
            val crashed = post(port, Endpoints.PASSTHROUGH_PATH, TOKEN, requestFrame(2, null))
            assertEquals(500, crashed.status)
        }
    }

    @Test
    fun rejectsMalformedAndOversizedFrames() {
        LocalPassthroughServer({ request -> PassthroughResponse(request.id, 200, emptyList(), "") }, TOKEN).use { server ->
            val port = server.start()
            val malformed = post(port, Endpoints.PASSTHROUGH_PATH, TOKEN, "{not json".toByteArray())
            assertEquals(400, malformed.status)
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                val head = buildString {
                    append("POST ${Endpoints.PASSTHROUGH_PATH} HTTP/1.1\r\n")
                    append("Host: 127.0.0.1\r\n")
                    append("${Endpoints.PASSTHROUGH_TOKEN_HEADER}: $TOKEN\r\n")
                    append("Content-Length: ${6 * 1024 * 1024}\r\n\r\n")
                }
                socket.getOutputStream().apply {
                    write(head.toByteArray())
                    flush()
                }
                assertEquals(400, socket.getInputStream().readReply().status)
            }
        }
    }

    @Test
    fun startIsSingleUseAndCloseReleasesThePort() {
        val server = LocalPassthroughServer({ request ->
            PassthroughResponse(request.id, 200, emptyList(), "")
        }, TOKEN)
        val port = server.start()
        assertThrows(IllegalStateException::class.java) { server.start() }
        server.close()
        server.close()
        assertThrows(IOException::class.java) { Socket("127.0.0.1", port).close() }
    }

    private fun requestFrame(id: Int, body: String?): ByteArray {
        val frame = PassthroughRequest(
            id = id,
            method = "POST",
            url = "https://api.changyan.com/mdm/x",
            headers = listOf(listOf("Accept", "application/json")),
            bodyBase64 = body?.let { base64(it) },
        )
        return WireJson.json.encodeToString(PassthroughRequest.serializer(), frame).toByteArray()
    }

    private fun post(port: Int, path: String, token: String?, body: ByteArray?): WireReply {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = TIMEOUT_MILLIS
        connection.readTimeout = TIMEOUT_MILLIS
        if (token != null) {
            connection.setRequestProperty(Endpoints.PASSTHROUGH_TOKEN_HEADER, token)
        }
        if (body != null) {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        return connection.reply().also { connection.disconnect() }
    }

    private fun get(port: Int, path: String, token: String): WireReply {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = TIMEOUT_MILLIS
        connection.readTimeout = TIMEOUT_MILLIS
        connection.setRequestProperty(Endpoints.PASSTHROUGH_TOKEN_HEADER, token)
        return connection.reply().also { connection.disconnect() }
    }

    private fun HttpURLConnection.reply(): WireReply {
        val status = responseCode
        val stream = if (status in 200..299) inputStream else errorStream
        val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        return WireReply(status, getHeaderField("Content-Type"), body)
    }

    private fun InputStream.readReply(): WireReply {
        val status = readWireLine().split(' ')[1].toInt()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readWireLine()
            if (line.isEmpty()) {
                break
            }
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        val body = readNBytes(length).toString(Charsets.UTF_8)
        return WireReply(status, headers["content-type"], body)
    }

    private fun InputStream.readWireLine(): String = buildString {
        while (true) {
            val byte = read()
            check(byte >= 0) { "EOF before a complete HTTP line" }
            if (byte == '\r'.code) {
                assertEquals('\n'.code, read())
                return@buildString
            }
            append(byte.toChar())
        }
    }

    private data class WireReply(val status: Int, val contentType: String?, val body: String)

    private companion object {
        const val TOKEN = "0123456789abcdef0123456789abcdef"
        const val TIMEOUT_MILLIS = 5000

        fun base64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())
    }
}
