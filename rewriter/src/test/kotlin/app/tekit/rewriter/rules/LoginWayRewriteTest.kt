package app.tekit.rewriter.rules

import app.tekit.rewriter.OriginResponse
import app.tekit.rewriter.RewriterRequest
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class LoginWayRewriteTest {
    @Test
    fun theFieldIsSetToOneAndOtherFieldsAreKept() {
        val response = checkNotNull(
            LoginWayRewrite.rewrite(
                request(),
                origin("""{"data":{"isMessageLogin":0,"other":"x"},"status":"200"}"""),
            ),
        )
        val root = Json.parseToJsonElement(response.text()).jsonObject
        assertEquals("200", root["status"]!!.jsonPrimitive.content)
        val data = root["data"]!!.jsonObject
        assertEquals(1, data["isMessageLogin"]!!.jsonPrimitive.int)
        assertEquals("x", data["other"]!!.jsonPrimitive.content)
    }

    @Test
    fun aMissingFieldIsAdded() {
        val response = checkNotNull(
            LoginWayRewrite.rewrite(request(), origin("""{"data":{"other":"x"},"status":"200"}""")),
        )
        val data = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonObject
        assertEquals(1, data["isMessageLogin"]!!.jsonPrimitive.int)
        assertEquals("x", data["other"]!!.jsonPrimitive.content)
    }

    @Test
    fun missingOrNullDataGetsAnObjectWithTheField() {
        for (body in listOf("""{"status":"200"}""", """{"data":null,"status":"200"}""")) {
            val response = checkNotNull(LoginWayRewrite.rewrite(request(), origin(body)))
            val data = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonObject
            assertEquals(1, data["isMessageLogin"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun thePayloadStatusFieldIsNotConsulted() {
        val response = checkNotNull(
            LoginWayRewrite.rewrite(
                request(),
                origin("""{"data":{"isMessageLogin":0},"status":"500"}"""),
            ),
        )
        val data = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonObject
        assertEquals(1, data["isMessageLogin"]!!.jsonPrimitive.int)
    }

    @Test
    fun nonObjectDataIsLeftUnchanged() {
        for (body in listOf("""{"data":[],"status":"200"}""", """{"data":"x"}""")) {
            assertNull(LoginWayRewrite.rewrite(request(), origin(body)))
        }
    }

    @Test
    fun nonPostAndNon200AnswersAreLeftUnchanged() {
        assertNull(
            LoginWayRewrite.rewrite(request(method = "GET"), origin("""{"data":{}}""")),
        )
        assertNull(
            LoginWayRewrite.rewrite(
                request(),
                OriginResponse(500, emptyList(), """{"data":{}}""".toByteArray()),
            ),
        )
    }

    @Test
    fun gzipIsDecodedBeforeRewritingAndReturnedAsIdentity() {
        val body = """{"data":{},"status":"200"}"""
        val response = checkNotNull(
            LoginWayRewrite.rewrite(
                request(),
                OriginResponse(200, listOf("Content-Encoding" to "gzip"), gzip(body)),
            ),
        )
        assertFalse(response.headers.any { it.first.equals("Content-Encoding", ignoreCase = true) })
        val data = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonObject
        assertEquals(1, data["isMessageLogin"]!!.jsonPrimitive.int)
    }

    @Test
    fun responseWithoutContentTypeGetsTheJsonType() {
        val response = checkNotNull(
            LoginWayRewrite.rewrite(
                request(),
                OriginResponse(200, emptyList(), """{"data":{}}""".toByteArray()),
            ),
        )
        assertEquals(
            "application/json;charset=utf-8",
            response.headers.first { it.first.equals("Content-Type", ignoreCase = true) }.second,
        )
    }

    @Test
    fun otherEncodingsAreLeftUnchanged() {
        assertNull(
            LoginWayRewrite.rewrite(
                request(),
                OriginResponse(
                    200,
                    listOf("Content-Encoding" to "br"),
                    """{"data":{}}""".toByteArray(),
                ),
            ),
        )
    }

    @Test
    fun oversizedAnswersAreNotRewritten() {
        val huge = ByteArray(LoginWayRewrite.MAX_BODY_BYTES + 1) { 'x'.code.toByte() }
        assertNull(
            LoginWayRewrite.rewrite(request(), OriginResponse(200, emptyList(), huge)),
        )
    }

    @Test
    fun invalidJsonIsReported() {
        for (body in listOf("not json", """["x"]""")) {
            assertThrows(UnexpectedOriginResponse::class.java) {
                LoginWayRewrite.rewrite(request(), origin(body))
            }
        }
    }

    private fun request(method: String = "POST") = RewriterRequest(
        method = method,
        host = Rules.HOST_API,
        target = "/mdm/loginWayV3",
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = ByteArray(0),
    )

    private fun origin(body: String) = OriginResponse(
        status = 200,
        headers = listOf("Content-Type" to "application/json;charset=utf-8"),
        body = body.toByteArray(),
    )

    private fun gzip(text: String): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(text.toByteArray()) }
        return output.toByteArray()
    }

    private fun app.tekit.rewriter.RewriterResponse.text(): String = body.toString(Charsets.UTF_8)
}
