package app.tekit.rewriter

import app.tekit.rewriter.RewriterPolicy
import app.tekit.rewriter.rules.MapMockAssets
import app.tekit.rewriter.rules.Route
import app.tekit.rewriter.rules.RouteAction
import app.tekit.rewriter.rules.RuleTable
import app.tekit.rewriter.rules.Rules
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RewriterServerTest {
    @Test
    fun connectTlsChoosesTheSniCertificateAndRoutesByTheConnectAuthority() {
        withServer { port ->
            tlsTunnel(port, connectTarget = "example.com:443", sni = "example.com", expected = EXAMPLE, verifyHostname = true) { tls ->
                assertEquals("http/1.1", tls.applicationProtocol)
                tls.send("GET /ok?from=client HTTP/1.1\r\nHost: different.example\r\n\r\n")
                val response = BufferedInputStream(tls.inputStream).readResponse()
                assertEquals(200, response.status)
                assertEquals("application/json; charset=utf-8", response.headers["content-type"])
                assertEquals("12", response.headers["content-length"])
                assertEquals("""{"code":200}""", response.body)
            }
        }
    }

    @Test
    fun unknownSniGetsTheDefaultCertificate() {
        withServer { port ->
            tlsTunnel(port, connectTarget = "example.com:443", sni = "unknown.test", expected = DEFAULT) { tls ->
                tls.send("GET /ok HTTP/1.1\r\nHost: example.com\r\n\r\n")
                assertEquals("""{"code":200}""", BufferedInputStream(tls.inputStream).readResponse().body)
            }
        }
    }

    @Test
    fun transparentTlsRoutesBySni() {
        withTransparentServer { port ->
            transparentTls(port, "example.com", EXAMPLE) { tls ->
                assertEquals("http/1.1", tls.applicationProtocol)
                tls.send("GET /ok HTTP/1.1\r\nHost: different.example\r\nConnection: close\r\n\r\n")
                val response = BufferedInputStream(tls.inputStream).readResponse()
                assertEquals(200, response.status)
                assertEquals("""{"code":200}""", response.body)
            }
        }
    }

    @Test
    fun transparentPlainHttpRoutesByHostHeader() {
        withTransparentServer { port ->
            openSocket(port).use { client ->
                client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
                val response = client.inputStream.readResponse()
                assertEquals(200, response.status)
                assertEquals("""{"code":200}""", response.body)
            }
        }
    }

    @Test
    fun connectPlainKeepsTheTunnelAliveUntilTheClientCloses() {
        withServer { port ->
            tunnel(port, "example.com:80") { client ->
                val input = BufferedInputStream(client.inputStream)
                client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\n\r\n")
                val first = input.readResponse()
                assertEquals(200, first.status)
                assertNull(first.headers["connection"])

                client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: keep-alive, CLOSE\r\n\r\n")
                val second = input.readResponse()
                assertEquals("close", second.headers["connection"])
                assertEquals(-1, input.read())
            }
        }
    }

    @Test
    fun forwardsChunkedRequestsAndStreamsChunkedResponses() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(
                MockResponse.Builder()
                    .code(201)
                    .addHeader("Connection", "x-origin-hop")
                    .addHeader("X-Origin-Hop", "discard")
                    .addHeader("X-Origin", "present")
                    .body("origin response")
                    .build(),
            )
            withServer { port ->
                tunnel(port, "127.0.0.1:${origin.port}") { client ->
                    client.send(
                        "POST /from-origin?x=1 HTTP/1.1\r\n" +
                            "Transfer-Encoding: chunked\r\nConnection: X-Request-Hop\r\n" +
                            "X-Request-Hop: discard\r\nProxy-Authorization: discard\r\nX-Request: present\r\n\r\n" +
                            "4;extension=sample\r\npart\r\n3\r\n123\r\n0\r\nTrailer-Field: discarded\r\n\r\n",
                    )
                    val response = BufferedInputStream(client.inputStream).readResponse()
                    assertEquals(201, response.status)
                    assertEquals("chunked", response.headers["transfer-encoding"])
                    assertNull(response.headers["content-length"])
                    assertNull(response.headers["x-origin-hop"])
                    assertEquals("present", response.headers["x-origin"])
                    assertEquals("origin response", response.body)

                    val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
                    assertEquals("POST", request.method)
                    assertEquals("/from-origin?x=1", request.target)
                    assertEquals("127.0.0.1:${origin.port}", request.headers["Host"])
                    assertEquals("part123", request.body?.utf8())
                    assertEquals("present", request.headers["X-Request"])
                    assertNull(request.headers["X-Request-Hop"])
                    assertNull(request.headers["Proxy-Authorization"])
                    assertNull(request.headers["Transfer-Encoding"])
                }
            }
        }
    }

    @Test
    fun rejectsNonConnectAndConnectWithoutPort() {
        withServer { port ->
            openSocket(port).use { client ->
                client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\n\r\n")
                val response = client.inputStream.readResponse()
                assertEquals(400, response.status)
                assertTrue(response.body.startsWith("Bad Request: Expected CONNECT"))
                assertEquals(-1, client.inputStream.read())
            }
            openSocket(port).use { client ->
                client.send("CONNECT example.com HTTP/1.1\r\n\r\n")
                assertEquals(400, client.inputStream.readResponse().status)
            }
        }
    }

    @Test
    fun transparentRequestWithoutHostIsRejected() {
        withTransparentServer { port ->
            openSocket(port).use { client ->
                client.send("GET /ok HTTP/1.1\r\n\r\n")
                val response = client.inputStream.readResponse()
                assertEquals(400, response.status)
                assertTrue(response.body.startsWith("Bad Request: Request has no destination"))
            }
        }
    }

    @Test
    fun anIncompleteConnectHeadIsA400() {
        withServer { port ->
            openSocket(port).use { client ->
                client.getOutputStream().write("CONNECT exa".toByteArray())
                client.getOutputStream().flush()
                client.shutdownOutput()
                val response = client.inputStream.readResponse()
                assertEquals(400, response.status)
                assertTrue(response.body.startsWith("Bad Request: Incomplete HTTP line"))
            }
        }
    }

    @Test
    fun upstreamFailureReturns502WithTheReason() {
        val upstream = OkHttpClient.Builder()
            .addInterceptor { throw IOException("origin unavailable") }
            .build()
        RewriterServer(routes, certificates(), upstream = upstream).use { server ->
            tunnel(server.start(), "example.com:80") { client ->
                client.send("GET /failed HTTP/1.1\r\nHost: example.com\r\n\r\n")
                val response = BufferedInputStream(client.inputStream).readResponse()
                assertEquals(502, response.status)
                assertEquals("Bad Gateway: IOException: origin unavailable", response.body)
            }
        }
    }

    @Test
    fun origin503And421AreReturnedAs500() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("unavailable").build())
            origin.enqueue(MockResponse.Builder().code(421).body("misdirected").build())
            val upstream = RewriterServer.upstreamClient().newBuilder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()
            RewriterServer(routes, certificates(), upstream = upstream).use { server ->
                tunnel(server.start(), "example.com:${origin.port}") { client ->
                    val input = BufferedInputStream(client.inputStream)
                    client.send("GET /unavailable HTTP/1.1\r\nHost: example.com\r\n\r\n")
                    assertEquals(500, input.readResponse().status)
                    client.send("GET /misdirected HTTP/1.1\r\nHost: example.com\r\n\r\n")
                    assertEquals(500, input.readResponse().status)
                    assertEquals(2, origin.requestCount)
                }
            }
        }
    }

    @Test
    fun servingCheckCodeClosesThePublisherWindowThroughTheCallback() {
        var active = false
        var served = 0
        val rules = Rules.create({ RewriterPolicy(localAdmin = active) }, MapMockAssets(emptyMap())) {
            served++
            active = false
        }
        val upstream = OkHttpClient.Builder()
            .addInterceptor { throw IOException("no origin") }
            .build()
        RewriterServer(rules, certificates(), upstream = upstream).use { server ->
            tunnel(server.start(), "api.changyan.com:80") { client ->
                val input = BufferedInputStream(client.inputStream)
                client.send("POST /mdm/sendMessageV3 HTTP/1.1\r\nHost: api.changyan.com\r\nContent-Length: 0\r\n\r\n")
                assertEquals(502, input.readResponse().status)

                active = true
                client.send("POST /mdm/sendMessageV3 HTTP/1.1\r\nHost: api.changyan.com\r\nContent-Length: 0\r\n\r\n")
                assertEquals(200, input.readResponse().status)

                client.send("POST /mdm/checkCodeV3 HTTP/1.1\r\nHost: api.changyan.com\r\nContent-Length: 0\r\n\r\n")
                assertEquals(200, input.readResponse().status)
                assertEquals(1, served)
                assertFalse(active)

                client.send("POST /mdm/sendMessageV3 HTTP/1.1\r\nHost: api.changyan.com\r\nContent-Length: 0\r\n\r\n")
                assertEquals(502, input.readResponse().status)
            }
        }
    }

    @Test
    fun rewritesHidingAppsThroughTheOrigin() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(
                MockResponse.Builder()
                    .addHeader("Content-Type", "application/json")
                    .body("""{"data":[{"appHide":[],"level":1,"class":"m"}],"status":"200"}""")
                    .build(),
            )
            val policy = RewriterPolicy(hiddenPackages = listOf("com.example.a"))
            val rules = Rules.create({ policy }, MapMockAssets(emptyMap()))
            val upstream = RewriterServer.upstreamClient().newBuilder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()
            RewriterServer(rules, certificates(), upstream = upstream).use { server ->
                tunnel(server.start(), "api.changyan.com:${origin.port}") { client ->
                    client.send(
                        "POST /mdm/getHidingApps HTTP/1.1\r\n" +
                            "Host: api.changyan.com\r\nContent-Length: 0\r\n\r\n",
                    )
                    val response = BufferedInputStream(client.inputStream).readResponse()
                    assertEquals(200, response.status)
                    assertTrue(response.body.contains("\"app.tekit\""))
                    assertTrue(response.body.contains("\"com.example.a\""))
                }
            }
            val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("/mdm/getHidingApps", request.target)
        }
    }

    @Test
    fun rewritesLoginWayThroughTheOrigin() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(
                MockResponse.Builder()
                    .addHeader("Content-Type", "application/json")
                    .body("""{"data":{},"status":"500"}""")
                    .build(),
            )
            val rules = Rules.create({ RewriterPolicy() }, MapMockAssets(emptyMap()))
            val upstream = RewriterServer.upstreamClient().newBuilder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()
            RewriterServer(rules, certificates(), upstream = upstream).use { server ->
                tunnel(server.start(), "api.changyan.com:${origin.port}") { client ->
                    client.send(
                        "POST /mdm/loginWayV3 HTTP/1.1\r\n" +
                            "Host: api.changyan.com\r\nContent-Length: 0\r\n\r\n",
                    )
                    val response = BufferedInputStream(client.inputStream).readResponse()
                    assertEquals(200, response.status)
                    val root = Json.parseToJsonElement(response.body).jsonObject
                    assertEquals(
                        "1",
                        root["data"]!!.jsonObject["isMessageLogin"]!!.jsonPrimitive.content,
                    )
                }
            }
            val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("/mdm/loginWayV3", request.target)
        }
    }

    @Test
    fun ipv6LoopbackServesWhenAvailable() {
        RewriterServer(
            routes,
            certificates(),
            mode = RewriterMode.TRANSPARENT,
        ).use { server ->
            val port = server.start()
            if (!server.hasIpv6()) return@use
            Socket().use { client ->
                client.soTimeout = 5000
                client.connect(InetSocketAddress(InetAddress.getByName("::1"), port), 5000)
                client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
                val response = client.inputStream.readResponse()
                assertEquals(200, response.status)
                assertEquals("""{"code":200}""", response.body)
            }
        }
    }

    @Test
    fun closesLiveClientsAndOnlyStartsOnce() {
        RewriterServer(routes, certificates()).use { server ->
            val port = server.start()
            assertThrows(IllegalStateException::class.java) { server.start() }
            tunnel(port, "example.com:80") { client ->
                server.close()
                server.close()
                assertEquals(-1, client.inputStream.read())
            }
        }
    }

    private fun withServer(block: (Int) -> Unit) {
        RewriterServer(routes, certificates()).use { block(it.start()) }
    }

    private fun withTransparentServer(block: (Int) -> Unit) {
        RewriterServer(
            routes,
            certificates(),
            mode = RewriterMode.TRANSPARENT,
        ).use { block(it.start()) }
    }

    private fun certificates(): Certificates = Certificates(
        listOf(CertEntry("example.com", CertSource.Resource(EXAMPLE))),
        CertSource.Resource(DEFAULT),
    )

    private fun tlsTunnel(
        port: Int,
        connectTarget: String,
        sni: String?,
        expected: String,
        verifyHostname: Boolean = false,
        block: (SSLSocket) -> Unit,
    ) {
        val raw = openSocket(port)
        try {
            raw.send("CONNECT $connectTarget HTTP/1.1\r\nHost: $connectTarget\r\n\r\n")
            assertEquals("HTTP/1.1 200 Connection Established", raw.inputStream.wireLine())
            assertEquals("", raw.inputStream.wireLine())
            val tls = tlsClient(raw, sni, expected, verifyHostname)
            tls.use { block(it) }
        } finally {
            raw.close()
        }
    }

    private fun transparentTls(port: Int, sni: String, expected: String, block: (SSLSocket) -> Unit) {
        val raw = openSocket(port)
        try {
            val tls = tlsClient(raw, sni, expected, verifyHostname = false)
            tls.use { block(it) }
        } finally {
            raw.close()
        }
    }

    private fun tlsClient(raw: Socket, sni: String?, expected: String, verifyHostname: Boolean): SSLSocket {
        val peer = resourceCertificate(expected)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("placeholder", peer)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val factory = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
        val tls = factory.createSocket(raw, sni ?: "127.0.0.1", 443, false) as SSLSocket
        tls.sslParameters = tls.sslParameters.apply {
            serverNames = if (sni == null) emptyList() else listOf(SNIHostName(sni))
            applicationProtocols = arrayOf("h2", "http/1.1")
            if (verifyHostname) endpointIdentificationAlgorithm = "HTTPS"
        }
        tls.startHandshake()
        assertEquals(
            String(peer.encoded, Charsets.ISO_8859_1),
            String((tls.session.peerCertificates.first() as X509Certificate).encoded, Charsets.ISO_8859_1),
        )
        return tls
    }

    private fun tunnel(port: Int, target: String, block: (Socket) -> Unit) {
        openSocket(port).use {
            it.send("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n")
            assertEquals("HTTP/1.1 200 Connection Established", it.inputStream.wireLine())
            assertEquals("", it.inputStream.wireLine())
            block(it)
        }
    }

    private fun openSocket(port: Int): Socket = Socket().apply {
        soTimeout = 5000
        connect(InetSocketAddress("127.0.0.1", port), 5000)
    }

    private fun resourceCertificate(resource: String): X509Certificate =
        javaClass.getResourceAsStream("/$resource")!!.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }

    private fun Socket.send(text: String) {
        getOutputStream().apply {
            write(text.toByteArray())
            flush()
        }
    }

    private data class WireResponse(val status: Int, val headers: Map<String, String>, val body: String)

    private fun InputStream.readResponse(): WireResponse {
        val status = wireLine().split(' ')[1].toInt()
        val headers = buildMap {
            while (true) {
                val line = wireLine()
                if (line.isEmpty()) break
                put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
            }
        }
        val bytes = if (headers["transfer-encoding"]?.contains("chunked") == true) {
            val body = ByteArrayOutputStream()
            while (true) {
                val size = wireLine().toInt(16)
                if (size == 0) break
                body.write(readNBytes(size))
                assertEquals("", wireLine())
            }
            assertEquals("", wireLine())
            body.toByteArray()
        } else {
            readNBytes(headers["content-length"]?.toInt() ?: 0)
        }
        return WireResponse(status, headers, bytes.toString(Charsets.UTF_8))
    }

    private fun InputStream.wireLine(): String = buildString {
        while (true) {
            val byte = read()
            check(byte >= 0) { "EOF before a complete HTTP line" }
            if (byte == '\r'.code) {
                assertEquals('\n'.code, read())
                break
            }
            append(byte.toChar())
        }
    }

    private companion object {
        const val EXAMPLE = "certs/example.com.pem"
        const val DEFAULT = "certs/default.pem"

        val routes = RuleTable(
            listOf(
                Route(
                    "example.com",
                    "/ok",
                    RouteAction.Mock(200, "application/json; charset=utf-8", """{"code":200}""".toByteArray()),
                ),
                Route("reject.example.com", "/reject", RouteAction.Reject),
            ),
        )
    }
}
