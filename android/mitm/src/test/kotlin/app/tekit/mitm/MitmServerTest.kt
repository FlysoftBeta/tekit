package app.tekit.mitm

import app.tekit.protocol.RpcException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class MitmServerTest {
    @Test
    fun tlsChoosesExampleCertificateAndRoutesBySniBeforeHost() = withServer { port ->
        tlsTunnel(port, "example.com", "certs/example.com.pem", verifyHostname = true) { tls ->
            assertEquals("http/1.1", tls.applicationProtocol)
            tls.send("GET /ok?from=client HTTP/1.1\r\nHost: different.example\r\n\r\n")
            val response = BufferedInputStream(tls.getInputStream()).readResponse()
            assertEquals(200, response.status)
            assertEquals("application/json; charset=utf-8", response.headers["content-type"])
            assertEquals("12", response.headers["content-length"])
            assertEquals("""{"code":200}""", response.body)
        }
    }

    @Test
    fun unlistedSniGetsDefaultCertificate() = withServer { port ->
        tlsTunnel(port, "foo.bar", "certs/default.pem") { tls ->
            assertEquals("CN=tekit-default", (tls.session.peerCertificates.first() as X509Certificate).subjectX500Principal.name)
        }
    }

    @Test
    fun withoutSniTlsRoutesByHostHeader() = withServer { port ->
        tlsTunnel(port, null, "certs/default.pem") { tls ->
            tls.send("GET /ok HTTP/1.1\r\nHost: example.com\r\n\r\n")
            assertEquals("""{"code":200}""", tls.getInputStream().readResponse().body)
        }
    }

    @Test
    fun wildcardCertificateAndRejectRoute() = withServer { port ->
        tlsTunnel(port, "reject.example.com", "certs/example.com.pem", verifyHostname = true) { tls ->
            tls.send("GET /reject HTTP/1.1\r\nHost: reject.example.com\r\n\r\n")
            val response = tls.getInputStream().readResponse()
            assertEquals(403, response.status)
            assertEquals("text/plain; charset=utf-8", response.headers["content-type"])
            assertEquals("Forbidden", response.body)
        }
    }

    @Test
    fun echoHandlerAndKeepAliveOnSameTunnel() = withServer { port ->
        tunnel(port, "fallback.test:80") { client ->
            val input = BufferedInputStream(client.getInputStream())
            client.send("POST /echo?x=1 HTTP/1.1\r\nHost: EXAMPLE.COM:80\r\nX-Demo: on\r\nContent-Length: 4\r\n\r\ndata")
            val echo = input.readResponse()
            assertEquals(200, echo.status)
            assertEquals("text/plain; charset=utf-8", echo.headers["content-type"])
            assertTrue(echo.body.startsWith("POST /echo?x=1\n"))
            assertTrue(echo.body.contains("X-Demo: on\n"))
            assertNull(echo.headers["connection"])

            client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: keep-alive, CLOSE\r\n\r\n")
            val mock = input.readResponse()
            assertEquals("""{"code":200}""", mock.body)
            assertEquals("close", mock.headers["connection"])
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun plainPassthroughForwardsChunkedRequestAndStreamsChunkedResponse() {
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
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(201, response.status)
                    assertEquals("chunked", response.headers["transfer-encoding"])
                    assertNull(response.headers["content-length"])
                    assertNull(response.headers["x-origin-hop"])
                    assertEquals("present", response.headers["x-origin"])
                    assertEquals("origin response", response.body)

                    val request = origin.takeRequest(5, TimeUnit.SECONDS)
                    assertNotNull(request)
                    checkNotNull(request)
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
    fun handlerFailureUpgradeAndUpstreamFailureReturnHttpErrors() {
        val routes = RouteTable(listOf(Route("example.com", "/fail", RouteAction.Handler("fail") { error("handler failed") })))
        val upstream = OkHttpClient.Builder().addInterceptor { throw IOException("origin unavailable") }.build()
        MitmServer(routes, TestMitm.certs, TestMitm.defaultCert, upstream = upstream).use { server ->
            tunnel(server.start(), "example.com:80") { client ->
                val input = BufferedInputStream(client.getInputStream())
                client.send("GET /fail HTTP/1.1\r\nHost: example.com\r\n\r\n")
                val failure = input.readResponse()
                assertEquals(500, failure.status)
                assertEquals("", failure.body)

                client.send("GET /fail HTTP/1.1\r\nHost: example.com\r\nUpgrade: websocket\r\n\r\n")
                assertEquals(502, input.readResponse().status)

                client.send("GET /upstream HTTP/1.1\r\nHost: example.com\r\n\r\n")
                val upstreamFailure = input.readResponse()
                assertEquals(502, upstreamFailure.status)
                assertEquals("Bad Gateway: IOException: origin unavailable", upstreamFailure.body)
            }
        }
    }

    @Test
    fun originRedirectAndRetryResponseAreForwardedWithoutFollowUps() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/other").body("redirect").build())
            origin.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("unavailable").build())
            origin.enqueue(MockResponse.Builder().body("unexpected follow-up").build())
            withServer { port ->
                tunnel(port, "127.0.0.1:${origin.port}") { client ->
                    val input = BufferedInputStream(client.getInputStream())
                    client.send("GET /redirect HTTP/1.1\r\n\r\n")
                    val redirect = input.readResponse()
                    assertEquals(302, redirect.status)
                    assertEquals("/other", redirect.headers["location"])
                    assertEquals("redirect", redirect.body)

                    client.send("GET /unavailable HTTP/1.1\r\n\r\n")
                    val unavailable = input.readResponse()
                    assertEquals(503, unavailable.status)
                    assertEquals("0", unavailable.headers["retry-after"])
                    assertEquals("unavailable", unavailable.body)
                    assertEquals(2, origin.requestCount)
                }
            }
        }
    }

    @Test
    fun upstreamFailureAfterHeadersClosesTheConnectionWithoutFinishingTheBody() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(
                MockResponse.Builder()
                    .body("partial")
                    .setHeader("Content-Length", 100)
                    .onResponseEnd(SocketEffect.CloseSocket())
                    .build(),
            )
            withServer { port ->
                tunnel(port, "127.0.0.1:${origin.port}") { client ->
                    client.send("GET /partial HTTP/1.1\r\n\r\n")
                    val input = BufferedInputStream(client.getInputStream())
                    assertTrue(input.wireLine().startsWith("HTTP/1.1 200 "))
                    assertEquals("Transfer-Encoding: chunked", input.wireLine())
                    assertEquals("", input.wireLine())
                    assertEquals("7\r\npartial\r\n", input.readAllBytes().toString(Charsets.UTF_8))
                }
            }
        }
    }

    @Test
    fun closesLiveClientsAndCanOnlyStartOnce() {
        builtinServer().use { server ->
            val port = server.start()
            assertThrows(IllegalStateException::class.java) { server.start() }
            tunnel(port, "example.com:80") { client ->
                server.close()
                server.close()
                assertEquals(-1, client.getInputStream().read())
            }
            assertThrows(IllegalStateException::class.java) { server.start() }
        }
    }

    @Test
    fun closesAnIdleTlsConnection() {
        builtinServer().use { server ->
            tlsTunnel(server.start(), "example.com", "certs/example.com.pem") { tls ->
                server.close()
                assertEquals(-1, tls.getInputStream().read())
            }
        }
    }

    @Test
    fun closeUnblocksTlsWhenTheClientStopsReading() {
        val body = ByteArray(8 * 1024 * 1024) { 'x'.code.toByte() }
        val action = RouteAction.Handler("largeResponse") { MitmResponse(200, emptyList(), body) }
        val routes = RouteTable(listOf(Route("example.com", "/large", action)))
        MitmServer(routes, TestMitm.certs, TestMitm.defaultCert).use { server ->
            tlsTunnel(server.start(), "example.com", "certs/example.com.pem") { tls ->
                tls.receiveBufferSize = 4096
                tls.send("GET /large HTTP/1.1\r\nHost: example.com\r\n\r\n")
                val input = tls.getInputStream()
                assertTrue(input.wireLine().startsWith("HTTP/1.1 200 "))
                assertEquals("Content-Length: ${body.size}", input.wireLine())
                assertEquals("", input.wireLine())
                assertEquals('x'.code, input.read())
                CompletableFuture.runAsync(server::close).get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun refusesNonConnectRequestsAndMissingCertificate() = withServer { port ->
        openSocket(port).use { client ->
            client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\n\r\n")
            assertEquals(405, client.getInputStream().readResponse().status)
            assertEquals(-1, client.getInputStream().read())
        }
        openSocket(port).use { client ->
            client.send("CONNECT example.com HTTP/1.1\r\n\r\n")
            assertEquals(405, client.getInputStream().readResponse().status)
        }
        assertThrows(RpcException::class.java) {
            MitmServer(TestMitm.routes, TestMitm.certs, CertSource.Resource("certs/missing.pem"))
        }
    }


    @Test
    fun ipv6LoopbackServesWhenAvailable() {
        MitmServer(TestMitm.routes, TestMitm.certs, TestMitm.defaultCert, mode = MitmMode.TRANSPARENT).use { server ->
            val port = server.start()
            if (!server.hasIpv6()) return@use
            Socket().use { client ->
                client.soTimeout = 5000
                client.connect(InetSocketAddress(InetAddress.getByName("::1"), port), 5000)
                client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
                val response = client.getInputStream().readResponse()
                assertEquals(200, response.status)
                assertEquals("""{"code":200}""", response.body)
            }
        }
    }

    @Test
    fun transparentPlainHttpRoutesByHostHeader() = withTransparentServer { port ->        openSocket(port).use { client ->
            client.send("GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
            val response = client.getInputStream().readResponse()
            assertEquals(200, response.status)
            assertEquals("""{"code":200}""", response.body)
        }
    }

    @Test
    fun transparentTlsRoutesBySni() = withTransparentServer { port ->
        transparentTls(port, "example.com", "certs/example.com.pem") { tls ->
            assertEquals("http/1.1", tls.applicationProtocol)
            tls.send("GET /ok HTTP/1.1\r\nHost: different.example\r\nConnection: close\r\n\r\n")
            val response = BufferedInputStream(tls.getInputStream()).readResponse()
            assertEquals(200, response.status)
            assertEquals("""{"code":200}""", response.body)
        }
    }

    @Test
    fun transparentApkRouteServesTheLocalFile() {
        val content = "apk bytes for the MDM download".toByteArray()
        val file = java.nio.file.Files.createTempFile("tekit-apk", ".apk")
        file.toFile().writeBytes(content)
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(content)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        try {
            val routes = BuiltinMitm.withApk("download.test", "/tekit/apk/", ApkFiles { requested ->
                file.toFile().takeIf { requested == md5 }
            })
            MitmServer(routes, TestMitm.certs, TestMitm.defaultCert, mode = MitmMode.TRANSPARENT).use { server ->
                val port = server.start()
                openSocket(port).use { client ->
                    client.send(
                        "GET /tekit/apk/$md5.apk HTTP/1.1\r\nHost: download.test\r\n" +
                            "Connection: close\r\n\r\n",
                    )
                    val response = client.getInputStream().readResponse()
                    assertEquals(200, response.status)
                    assertEquals("application/vnd.android.package-archive", response.headers["content-type"])
                    assertEquals(content.size.toString(), response.headers["content-length"])
                    assertEquals(String(content), response.body)
                }
                openSocket(port).use { client ->
                    client.send(
                        "GET /tekit/apk/${"0".repeat(32)}.apk HTTP/1.1\r\nHost: download.test\r\n" +
                            "Connection: close\r\n\r\n",
                    )
                    assertEquals(404, client.getInputStream().readResponse().status)
                }
            }
        } finally {
            file.toFile().delete()
        }
    }

    @Test
    fun handlerReturningNullForwardsToTheOrigin() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().body("origin response").build())
            val routes = RouteTable(
                listOf(Route("127.0.0.1", "/forward", RouteAction.Handler("conditional") { null })),
            )
            MitmServer(routes, TestMitm.certs, TestMitm.defaultCert).use { server ->
                tunnel(server.start(), "127.0.0.1:${origin.port}") { client ->
                    client.send("GET /forward HTTP/1.1\r\n\r\n")
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(200, response.status)
                    assertEquals("origin response", response.body)
                    val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
                    assertEquals("GET", request.method)
                    assertEquals("/forward", request.target)
                }
            }
        }
    }

    @Test
    fun rewriteRouteBuffersAndRewritesTheDirectOriginAnswer() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(
                MockResponse.Builder()
                    .addHeader("Content-Type", "application/json")
                    .body("""{"data":[{"appHide":[],"level":1,"class":"m"}],"status":"200"}""")
                    .build(),
            )
            val routes = RouteTable(
                listOf(
                    Route(
                        "api.changyan.com",
                        HidingApps.PATH,
                        RouteAction.Rewrite("getHidingApps") { request, response ->
                            HidingApps.rewrite(request, response, listOf("com.example.a"))
                        },
                    ),
                ),
            )
            val upstream = OkHttpClient.Builder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()
            MitmServer(routes, TestMitm.certs, TestMitm.defaultCert, upstream = upstream).use { server ->
                tunnel(server.start(), "api.changyan.com:${origin.port}") { client ->
                    client.send(
                        "POST ${HidingApps.PATH} HTTP/1.1\r\n" +
                            "Host: api.changyan.com:${origin.port}\r\nContent-Length: 0\r\n\r\n",
                    )
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(200, response.status)
                    assertTrue(response.body.contains("\"app.tekit\""))
                    assertTrue(response.body.contains("\"com.example.a\""))
                }
            }
            val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(HidingApps.PATH, request.target)
        }
    }

    @Test
    fun xktptapiSmdmRewriteUsesThePlainSchema() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(
                MockResponse.Builder()
                    .addHeader("Content-Type", "application/json")
                    .body("""{"status":"200","data":[]}""")
                    .build(),
            )
            val routes = RouteTable(
                listOf(
                    Route(
                        "xktptapi.changyan.com",
                        XktptapiHidingApps.SMDM_PATH,
                        RouteAction.Rewrite("xktptapiHidingApps") { request, response ->
                            XktptapiHidingApps.rewrite(request, response, listOf("com.example.a"))
                        },
                    ),
                ),
            )
            val upstream = OkHttpClient.Builder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()
            MitmServer(routes, TestMitm.certs, TestMitm.defaultCert, upstream = upstream).use { server ->
                tunnel(server.start(), "xktptapi.changyan.com:${origin.port}") { client ->
                    client.send(
                        "POST ${XktptapiHidingApps.SMDM_PATH} HTTP/1.1\r\n" +
                            "Host: xktptapi.changyan.com:${origin.port}\r\nContent-Length: 0\r\n\r\n",
                    )
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(200, response.status)
                    assertTrue(response.body.contains("\"app.tekit\""))
                    assertTrue(response.body.contains("\"com.example.a\""))
                    assertFalse(response.body.contains("\"class\""))
                }
            }
            val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(XktptapiHidingApps.SMDM_PATH, request.target)
        }
    }

    @Test
    fun rewriteRouteRewritesTheRelayedAnswer() {
        val routes = RouteTable(
            listOf(
                Route(
                    "api.changyan.com",
                    HidingApps.PATH,
                    RouteAction.Rewrite("getHidingApps") { request, response ->
                        HidingApps.rewrite(request, response, listOf("com.example.a"))
                    },
                ),
            ),
        )
        var relayed = false
        val relay = MitmRelay { _, _, _, _ ->
            relayed = true
            MitmResponse(
                200,
                listOf("Content-Type" to "application/json"),
                """{"data":[{"appHide":[],"level":4,"class":"m"}],"status":"200"}""".toByteArray(),
            )
        }
        relayServer(routes, relay).use { server ->
            tunnel(server.start(), "api.changyan.com:443") { client ->
                client.send(
                    "POST ${HidingApps.PATH} HTTP/1.1\r\n" +
                        "Host: api.changyan.com\r\nContent-Length: 0\r\n\r\n",
                )
                val response = BufferedInputStream(client.getInputStream()).readResponse()
                assertEquals(200, response.status)
                assertTrue(response.body.contains("\"app.tekit\""))
                assertTrue(response.body.contains("\"com.example.a\""))
            }
        }
        assertTrue(relayed)
    }

    @Test
    fun relayResponseWinsOverTheOrigin() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().body("origin response").build())
            var relayedMethod: String? = null
            var relayedUrl: String? = null
            var relayedHeaders: List<Pair<String, String>> = emptyList()
            var relayedBody: String? = null
            val relay = MitmRelay { method, url, headers, body ->
                relayedMethod = method
                relayedUrl = url
                relayedHeaders = headers
                relayedBody = body?.toString(Charsets.UTF_8)
                MitmResponse(207, listOf("Content-Type" to "text/plain; charset=utf-8"), "relayed".toByteArray())
            }
            relayServer(relay).use { server ->
                tunnel(server.start(), "api.changyan.com:${origin.port}") { client ->
                    client.send(
                        "POST /relay?x=1 HTTP/1.1\r\nHost: api.changyan.com:${origin.port}\r\n" +
                            "Connection: keep-alive\r\nX-Request: present\r\nContent-Length: 4\r\n\r\ndata",
                    )
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(207, response.status)
                    assertEquals("relayed", response.body)
                }
            }
            assertEquals(0, origin.requestCount)
            assertEquals("POST", relayedMethod)
            assertEquals("http://api.changyan.com:${origin.port}/relay?x=1", relayedUrl)
            assertEquals("data", relayedBody)
            assertTrue(relayedHeaders.any { it.first.equals("X-Request", true) && it.second == "present" })
            assertNull(relayedHeaders.firstOrNull { it.first.equals("Connection", true) })
        }
    }

    @Test
    fun relayReturningNullForwardsDirectlyToTheOrigin() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().body("origin response").build())
            relayServer(MitmRelay { _, _, _, _ -> null }).use { server ->
                tunnel(server.start(), "api.changyan.com:${origin.port}") { client ->
                    client.send("GET /direct HTTP/1.1\r\nHost: api.changyan.com:${origin.port}\r\n\r\n")
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(200, response.status)
                    assertEquals("origin response", response.body)
                }
            }
            val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            assertEquals("/direct", request.target)
        }
    }

    @Test
    fun relayFailureIsAnsweredWithoutTouchingTheOrigin() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().body("origin response").build())
            val relay = MitmRelay { _, _, _, _ -> throw IOException("boot network down") }
            relayServer(relay).use { server ->
                tunnel(server.start(), "api.changyan.com:${origin.port}") { client ->
                    client.send("GET /relay HTTP/1.1\r\nHost: api.changyan.com:${origin.port}\r\n\r\n")
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(502, response.status)
                    assertEquals("Bad Gateway: IOException: boot network down", response.body)
                }
            }
            assertEquals(0, origin.requestCount)
        }
    }

    @Test
    fun relayOnlyHandlesTheNetworkHost() {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getByName("127.0.0.1"), 0)
            origin.enqueue(MockResponse.Builder().body("origin response").build())
            val relay = MitmRelay { _, _, _, _ -> MitmResponse(502, emptyList(), ByteArray(0)) }
            val routes = RouteTable(
                listOf(Route("127.0.0.1", "/forward", RouteAction.Handler("conditional") { null })),
            )
            MitmServer(routes, TestMitm.certs, TestMitm.defaultCert, relay = relay).use { server ->
                tunnel(server.start(), "127.0.0.1:${origin.port}") { client ->
                    client.send("GET /forward HTTP/1.1\r\n\r\n")
                    val response = BufferedInputStream(client.getInputStream()).readResponse()
                    assertEquals(200, response.status)
                    assertEquals("origin response", response.body)
                }
            }
        }
    }

    private fun relayServer(relay: MitmRelay): MitmServer = relayServer(RouteTable(emptyList()), relay)

    private fun relayServer(routes: RouteTable, relay: MitmRelay): MitmServer {
        val upstream = OkHttpClient.Builder()
            .dns { listOf(InetAddress.getByName("127.0.0.1")) }
            .build()
        return MitmServer(
            routes,
            TestMitm.certs,
            TestMitm.defaultCert,
            upstream = upstream,
            relay = relay,
        )
    }

    private fun withTransparentServer(block: (Int) -> Unit) {
        MitmServer(TestMitm.routes, TestMitm.certs, TestMitm.defaultCert, mode = MitmMode.TRANSPARENT)
            .use { block(it.start()) }
    }

    private fun transparentTls(port: Int, host: String, resource: String, block: (SSLSocket) -> Unit) {
        val raw = openSocket(port)
        val certificate = javaClass.getResourceAsStream("/$resource")!!.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("placeholder", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val factory = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
        val tls = factory.createSocket(raw, host, 443, false) as SSLSocket
        tls.use {
            it.sslParameters = it.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
                applicationProtocols = arrayOf("h2", "http/1.1")
                endpointIdentificationAlgorithm = "HTTPS"
            }
            it.startHandshake()
            assertArrayEquals(certificate.encoded, it.session.peerCertificates.first().encoded)
            block(it)
        }
    }
    private fun withServer(block: (Int) -> Unit) {
        builtinServer().use { block(it.start()) }
    }

    private fun builtinServer() = MitmServer(TestMitm.routes, TestMitm.certs, TestMitm.defaultCert)

    private fun tlsTunnel(
        port: Int,
        host: String?,
        resource: String,
        verifyHostname: Boolean = false,
        block: (SSLSocket) -> Unit,
    ) = tunnel(port, "different.example:443") { raw ->
        val certificate = javaClass.getResourceAsStream("/$resource")!!.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("placeholder", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val factory = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
        val tls = factory.createSocket(raw, host ?: "127.0.0.1", 443, false) as SSLSocket
        tls.use {
            it.sslParameters = it.sslParameters.apply {
                serverNames = if (host == null) emptyList() else listOf(SNIHostName(host))
                applicationProtocols = arrayOf("h2", "http/1.1")
                if (verifyHostname) endpointIdentificationAlgorithm = "HTTPS"
            }
            it.startHandshake()
            assertArrayEquals(certificate.encoded, it.session.peerCertificates.first().encoded)
            block(it)
        }
    }

    private fun tunnel(port: Int, target: String, block: (Socket) -> Unit) {
        openSocket(port).use {
            it.send("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n")
            val input = it.getInputStream()
            assertEquals("HTTP/1.1 200 Connection Established", input.wireLine())
            assertEquals("", input.wireLine())
            block(it)
        }
    }

    private fun openSocket(port: Int): Socket = Socket().apply {
        soTimeout = 5000
        connect(InetSocketAddress("127.0.0.1", port), 5000)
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
        val bytes = if (headers["transfer-encoding"] == "chunked") {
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
}

private object TestMitm {
    val routes = RouteTable(
        listOf(
            Route("example.com", "/ok", RouteAction.Mock(200, "application/json; charset=utf-8", """{"code":200}""")),
            Route("reject.example.com", "/reject", RouteAction.Reject),
            Route("example.com", "/echo", RouteAction.Handler("echo") { request ->
                val body = buildString {
                    appendLine("${request.method} ${request.target}")
                    for ((name, value) in request.headers) {
                        appendLine("$name: $value")
                    }
                }
                MitmResponse(200, listOf("Content-Type" to "text/plain; charset=utf-8"), body.toByteArray())
            }),
        ),
    )

    val certs = listOf(
        CertEntry("example.com", CertSource.Resource("certs/example.com.pem")),
        CertEntry("*.example.com", CertSource.Resource("certs/example.com.pem")),
    )
    val defaultCert = CertSource.Resource("certs/default.pem")
}
