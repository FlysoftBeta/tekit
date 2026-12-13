package app.tekit.rewriter

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpTest {
    @Test
    fun parsesTheRequestLineAndHeaders() {
        val reader = reader("POST /a?b=c HTTP/1.1\r\nHost: example.com\r\nX-Test: one\r\n\r\n")
        val head = checkNotNull(reader.readHead())
        assertEquals("POST", head.method)
        assertEquals("/a?b=c", head.target)
        assertEquals(listOf("Host" to "example.com", "X-Test" to "one"), head.headers)
        assertFalse(head.close)
        assertEquals(emptyList<String>(), head.headers.values("Missing"))
    }

    @Test
    fun eofBeforeARequestReturnsNull() {
        assertNull(reader("").readHead())
    }

    @Test
    fun readsAContentLengthBody() {
        val reader = reader("POST /x HTTP/1.1\r\nContent-Length: 5\r\n\r\ndata!")
        val head = checkNotNull(reader.readHead())
        assertEquals("data!", String(reader.readBody(head.headers, ByteArrayOutputStream()), Charsets.ISO_8859_1))
    }

    @Test
    fun readsAChunkedBodyWithExtensionAndTrailer() {
        val reader = reader(
            "POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "4;extension=sample\r\npart\r\n3\r\n123\r\n0\r\nTrailer-Field: discarded\r\n\r\n",
        )
        val head = checkNotNull(reader.readHead())
        assertEquals("part123", String(reader.readBody(head.headers, ByteArrayOutputStream()), Charsets.ISO_8859_1))
    }

    @Test
    fun answersExpectContinueBeforeReadingABody() {
        val output = ByteArrayOutputStream()
        val reader = reader("POST /x HTTP/1.1\r\nExpect: 100-continue\r\nContent-Length: 2\r\n\r\nok")
        val head = checkNotNull(reader.readHead())
        reader.readBody(head.headers, output)
        assertEquals("HTTP/1.1 100 Continue\r\n\r\n", output.toString(Charsets.ISO_8859_1.name()))
    }

    @Test
    fun connectionCloseIsCaseInsensitiveAndTokenised() {
        val head = checkNotNull(
            reader("GET / HTTP/1.1\r\nConnection: keep-alive, CLOSE\r\n\r\n").readHead(),
        )
        assertTrue(head.close)
    }

    @Test
    fun rejectsConflictingFraming() {
        val reader = reader(
            "POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n",
        )
        val head = checkNotNull(reader.readHead())
        assertThrows(RewriterException::class.java) { reader.readBody(head.headers, ByteArrayOutputStream()) }
    }

    @Test
    fun rejectsMultipleOrInvalidContentLength() {
        for (headers in listOf(
            "Content-Length: 1\r\nContent-Length: 1\r\n",
            "Content-Length: -1\r\n",
            "Content-Length: 999999999\r\n",
            "Transfer-Encoding: gzip\r\n",
        )) {
            val reader = reader("POST /x HTTP/1.1\r\n$headers\r\n")
            val head = checkNotNull(reader.readHead())
            assertThrows(RewriterException::class.java) { reader.readBody(head.headers, ByteArrayOutputStream()) }
        }
    }

    @Test
    fun rejectsInvalidRequestLinesAndHeaders() {
        for (request in listOf(
            "GET / HTTP/1.0\r\n\r\n",
            "GET /x\r\n\r\n",
            "GET  /x HTTP/1.1\r\n\r\n",
            "GET /x HTTP/1.1\r\nBad Header: x\r\n\r\n",
            "GET /x HTTP/1.1\r\nNoColon\r\n\r\n",
        )) {
            assertThrows(RewriterException::class.java) { reader(request).readHead() }
        }
    }

    @Test
    fun writesContentLengthForBodiesAndNoneFor204() {
        val output = ByteArrayOutputStream()
        output.writeResponse(textResponse(200, "hello"), "GET", close = false)
        assertEquals(
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: 5\r\n\r\nhello",
            output.toString(Charsets.ISO_8859_1.name()),
        )

        val empty = ByteArrayOutputStream()
        empty.writeResponse(RewriterResponse(204), "GET", close = true)
        assertEquals(
            "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n",
            empty.toString(Charsets.ISO_8859_1.name()),
        )
    }

    private fun reader(text: String): HttpReader = HttpReader(ByteArrayInputStream(text.toByteArray()))
}
