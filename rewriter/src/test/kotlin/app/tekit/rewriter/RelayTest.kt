package app.tekit.rewriter

import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayTest {
    @Test
    fun keepsTheAuthorityPortAndAppendsTheTarget() {
        assertEquals(
            "http://example.com:8080/a?b=c",
            upstreamUrl("http://example.com:8080/".toHttpUrl(), "/a?b=c").toString(),
        )
        assertEquals(
            "https://example.com/a",
            upstreamUrl("https://example.com/".toHttpUrl(), "/a").toString(),
        )
    }

    @Test
    fun readBoundedReturnsAWholeBodyUnderTheLimit() {
        val bytes = ByteArray(10) { it.toByte() }
        val source = Buffer().write(bytes)
        val prefix = Buffer()

        assertFalse(readBounded(source, prefix, 16))
        assertEquals(10L, prefix.size)
        assertArrayEquals(bytes, prefix.readByteArray())
    }

    @Test
    fun readBoundedStopsAtTheLimitAndLeavesTheRestForStreaming() {
        val bytes = ByteArray(20) { it.toByte() }
        val source = Buffer().write(bytes)
        val prefix = Buffer()

        assertTrue(readBounded(source, prefix, 8))
        assertEquals(9L, prefix.size)
        assertEquals(11L, source.size)
    }
}

