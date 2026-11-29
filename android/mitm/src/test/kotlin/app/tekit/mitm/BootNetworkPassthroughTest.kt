package app.tekit.mitm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.PassthroughResponse
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BootNetworkPassthroughTest {
    @Test
    fun executeFallsBackToTheOriginWhenNoBootNetworkIsPresent() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().code(201).addHeader("X-Origin", "yes").body("origin body").build())
            origin.enqueue(MockResponse.Builder().body("second body").build())
            BootNetworkPassthrough(certificatePem(), statusUrl = refusedStatusUrl()).use { client ->
                assertFalse(client.available())
                val response = client.execute(
                    "POST",
                    "http://127.0.0.1:${origin.port}/direct",
                    listOf("X-Request" to "present"),
                    "payload".toByteArray(),
                )
                assertEquals(201, response.status)
                assertEquals("origin body", String(response.body))
                assertTrue(response.headers.any { it.first.equals("X-Origin", true) && it.second == "yes" })

                val get = client.execute("GET", "http://127.0.0.1:${origin.port}/second", emptyList(), null)
                assertEquals(200, get.status)
                assertEquals("second body", String(get.body))

                val post = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("POST", post.method)
                assertEquals("/direct", post.target)
                assertEquals("payload", post.body?.utf8())
                assertEquals("present", post.headers["X-Request"])
                val getRequest = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("GET", getRequest.method)
                assertEquals("/second", getRequest.target)
            }
        }
    }

    @Test
    fun relayRequiresTheBootNetwork() {
        BootNetworkPassthrough(certificatePem(), statusUrl = refusedStatusUrl()).use { client ->
            val error = assertThrows(BootNetworkUnavailableException::class.java) {
                client.relay("GET", "https://api.changyan.com/mdm/x", emptyList(), null)
            }
            assertTrue(checkNotNull(error.message).contains("not available"))
        }
    }

    @Test
    fun requiresAUsableCertificate() {
        assertThrows(RpcException::class.java) { BootNetworkPassthrough("") }
        val error = assertThrows(RpcException::class.java) {
            BootNetworkPassthrough("-----BEGIN CERTIFICATE-----\nnot a certificate\n-----END CERTIFICATE-----")
        }
        assertEquals(ErrorCode.INTERNAL, error.code)
    }

    @Test
    fun relaysConcurrentFramesOverOneWebSocket() {
        MockWebServer().use { status ->
            MockWebServer().use { socketServer ->
                status.start(InetAddress.getByName("127.0.0.1"), 0)
                socketServer.start(InetAddress.getByName("127.0.0.1"), 0)
                status.enqueue(MockResponse.Builder().body(BOOT_STATUS).build())
                socketServer.enqueue(MockResponse.Builder().webSocketUpgrade(EchoPassthrough()).build())
                BootNetworkPassthrough(
                    certificatePem(),
                    statusUrl = "http://127.0.0.1:${status.port}/status",
                    passthroughUrl = "ws://127.0.0.1:${socketServer.port}/passthrough",
                ).use { client ->
                    assertTrue(client.available())
                    val first = CompletableFuture.supplyAsync {
                        client.relay("POST", "https://api.changyan.com/one", listOf("X-A" to "1"), "one".toByteArray())
                    }
                    val second = CompletableFuture.supplyAsync {
                        client.relay("GET", "https://api.changyan.com/two", emptyList(), null)
                    }
                    val firstResponse = first.get(10, TimeUnit.SECONDS)
                    val secondResponse = second.get(10, TimeUnit.SECONDS)
                    assertEquals(200, firstResponse.status)
                    assertEquals("reply:https://api.changyan.com/one", String(firstResponse.body))
                    assertEquals("reply:https://api.changyan.com/two", String(secondResponse.body))
                    assertEquals(1, socketServer.requestCount)
                }
            }
        }
    }

    /** Echoes one `PassthroughRequest` frame back as a `PassthroughResponse` with the same id. */
    private class EchoPassthrough : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val request = WireJson.json.decodeFromString(PassthroughRequest.serializer(), text)
            val encoded = Base64.getEncoder().encodeToString("reply:${request.url}".toByteArray())
            val reply = PassthroughResponse(
                id = request.id,
                status = 200,
                headers = listOf(listOf("Content-Type", "text/plain")),
                bodyBase64 = encoded,
            )
            webSocket.send(WireJson.json.encodeToString(PassthroughResponse.serializer(), reply))
        }
    }

    private fun refusedStatusUrl(): String {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        return "http://127.0.0.1:$port/status"
    }

    private fun certificatePem(): String =
        checkNotNull(javaClass.getResourceAsStream("/certs/default.pem")).use {
            it.readBytes().toString(Charsets.UTF_8)
        }

    private companion object {
        const val BOOT_STATUS = """{"network":"tekit","role":"boot","version":1}"""
    }
}
