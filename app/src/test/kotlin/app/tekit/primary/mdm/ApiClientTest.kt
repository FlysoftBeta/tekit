package app.tekit.primary.mdm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiClientTest {
    @Test
    fun anHttpsUrlIsAccepted() {
        val url = requireHttpsUrl("https://cdn.example/app.apk")

        assertEquals("https", url.protocol)
        assertEquals("cdn.example", url.host)
    }

    @Test
    fun anythingButHttpsIsRejected() {
        assertEquals(
            ErrorCode.INTERNAL,
            assertThrows(RpcException::class.java) {
                requireHttpsUrl("http://cdn.example/app.apk")
            }.code,
        )
        assertThrows(RpcException::class.java) {
            requireHttpsUrl("ftp://cdn.example/app.apk")
        }
        assertThrows(RpcException::class.java) {
            requireHttpsUrl("not a url")
        }
        assertThrows(RpcException::class.java) {
            requireHttpsUrl("https://")
        }
    }

    @Test
    fun loopbackHostsAreRejected() {
        listOf(
            "https://localhost/app.apk",
            "https://127.0.0.1/app.apk",
            "https://127.1.2.3/app.apk",
            "https://[::1]/app.apk",
            "https://0.0.0.0/app.apk",
        ).forEach { raw ->
            assertThrows(raw, RpcException::class.java) { requireHttpsUrl(raw) }
        }
    }

    @Test
    fun redirectsResolveAbsoluteAndRelativeLocations() {
        val base = URL("https://cdn.example/a/b.apk")

        assertEquals(
            "https://other.example/c.apk",
            redirectTarget(base, "https://other.example/c.apk", redirects = 0).toString(),
        )
        assertEquals(
            "https://cdn.example/c.apk",
            redirectTarget(base, "../c.apk", redirects = 1).toString(),
        )
    }

    @Test
    fun aRedirectToAnythingButHttpsIsRejected() {
        val base = URL("https://cdn.example/app.apk")

        val failure = assertThrows(RpcException::class.java) {
            redirectTarget(base, "http://cdn.example/app.apk", redirects = 0)
        }
        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertThrows(RpcException::class.java) {
            redirectTarget(base, null, redirects = 0)
        }
        assertThrows(RpcException::class.java) {
            redirectTarget(base, "  ", redirects = 0)
        }
    }

    @Test
    fun theFourthRedirectIsRejected() {
        val base = URL("https://cdn.example/app.apk")
        val location = "https://cdn.example/next.apk"

        assertEquals(
            "https://cdn.example/next.apk",
            redirectTarget(base, location, redirects = ApiClient.MAX_REDIRECTS - 1).toString(),
        )
        assertThrows(RpcException::class.java) {
            redirectTarget(base, location, redirects = ApiClient.MAX_REDIRECTS)
        }
    }

    @Test
    fun copyingCountsTheBytesAndHashesTheContent() {
        val input = ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))
        val output = ByteArrayOutputStream()

        val (size, md5) = copyAndDigest(input, output, maxBytes = 5)

        assertEquals(5L, size)
        assertEquals("5d41402abc4b2a76b9719d911017c592", md5)
        assertEquals("hello", output.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun aCopyLargerThanTheLimitIsRejected() {
        val failure = assertThrows(RpcException::class.java) {
            copyAndDigest(
                ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8)),
                ByteArrayOutputStream(),
                maxBytes = 4,
            )
        }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertTrue(failure.message.orEmpty().contains("超过"))
    }

    @Test
    fun theDownloadedDigestMustMatchTheCatalogueRow() {
        requireDownloadedMd5("5d41402abc4b2a76b9719d911017c592", "5D41402ABC4B2A76B9719D911017C592")

        val failure = assertThrows(RpcException::class.java) {
            requireDownloadedMd5("5d41402abc4b2a76b9719d911017c592", "00000000000000000000000000000000")
        }
        assertEquals(ErrorCode.PROTOCOL, failure.code)
    }

    @Test
    fun theDownloadBoundsAreTheDocumentedOnes() {
        assertEquals(512L * 1024 * 1024, ApiClient.MAX_APK_BYTES)
        assertEquals(512 * 1024, ApiClient.MAX_ICON_BYTES)
        assertEquals(3, ApiClient.MAX_REDIRECTS)
    }

    @Test
    fun onlyTheBootForbiddenAnswerTriggersThePassthroughFallback() {
        assertTrue(
            RpcException(
                ErrorCode.INTERNAL,
                "HTTPS 请求返回 HTTP 403：Forbidden",
            ).isBootForbidden(),
        )
        assertFalse(
            RpcException(
                ErrorCode.INTERNAL,
                """HTTPS 请求返回 HTTP 403：{"status":"403"}""",
            ).isBootForbidden(),
        )
        assertFalse(
            RpcException(ErrorCode.UNAVAILABLE, "HTTPS 请求返回 HTTP 403：Forbidden").isBootForbidden(),
        )
    }
}
