package app.tekit.rewriter.rules

import app.tekit.protocol.Endpoints
import app.tekit.rewriter.OriginResponse
import app.tekit.rewriter.RewriterRequest
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HidingRewriteTest {
    @Test
    fun packagesGoIntoTheHighestLevelAndKeepTheApiClass() {
        val body = """
            {"data":[
              {"appHide":[{"appName":"A","hidingFlag":1,"packageName":"com.example.a",
                "class":"com.iflytek.edu.mdm.model.AppHide"}],"level":0,
                "class":"com.iflytek.edu.mdm.model.AppHideModel"},
              {"appHide":[],"level":2,"class":"com.iflytek.edu.mdm.model.AppHideModel"}
            ],"class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}
        """.trimIndent()
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                origin(body),
                listOf(Endpoints.APP_PACKAGE, "com.example.a", "com.example.b"),
                HidingStyle.API,
            ),
        )
        val root = Json.parseToJsonElement(response.text()).jsonObject
        assertEquals("200", root["status"]?.jsonPrimitive?.contentOrNull)
        val data = root["data"]!!.jsonArray
        assertEquals(2, data.size)
        val highest = data[1].jsonObject
        assertEquals(2, highest["level"]!!.jsonPrimitive.int)
        val hidden = highest["appHide"]!!.jsonArray
        assertEquals(
            listOf(Endpoints.APP_PACKAGE, "com.example.a", "com.example.b"),
            hidden.map { it.jsonObject["packageName"]!!.jsonPrimitive.content },
        )
        for (entry in hidden) {
            val item = entry.jsonObject
            assertEquals("", item["appName"]!!.jsonPrimitive.content)
            assertEquals(1, item["hidingFlag"]!!.jsonPrimitive.int)
            assertEquals("com.iflytek.edu.mdm.model.AppHide", item["class"]!!.jsonPrimitive.content)
        }
        assertTrue(response.headers.none { it.first.equals("Content-Encoding", ignoreCase = true) })
    }

    @Test
    fun anExistingEntryAtTheHighestLevelIsRaisedToHidingInsteadOfDuplicated() {
        val body = """
            {"data":[{"appHide":[
              {"appName":"","hidingFlag":1,"packageName":"app.tekit","class":"com.iflytek.edu.mdm.model.AppHide"},
              {"appName":"A","hidingFlag":0,"packageName":"com.example.a","class":"com.iflytek.edu.mdm.model.AppHide"}
            ],"level":3,"class":"com.iflytek.edu.mdm.model.AppHideModel"}],"status":"200"}
        """.trimIndent()
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                origin(body),
                listOf(Endpoints.APP_PACKAGE, "com.example.a"),
                HidingStyle.API,
            ),
        )
        val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
            .jsonArray[0].jsonObject["appHide"]!!.jsonArray
        assertEquals(2, hidden.size)
        val example = hidden.first { it.jsonObject["packageName"]!!.jsonPrimitive.content == "com.example.a" }
        assertEquals(1, example.jsonObject["hidingFlag"]!!.jsonPrimitive.int)
        assertEquals("A", example.jsonObject["appName"]!!.jsonPrimitive.content)
    }

    @Test
    fun anAlreadyHiddenPackageLeavesTheResponseUnchanged() {
        val body = """
            {"data":[{"appHide":[
              {"appName":"","hidingFlag":1,"packageName":"app.tekit"},
              {"appName":"","hidingFlag":1,"packageName":"com.example.a"}
            ],"level":1}],"status":"200"}
        """.trimIndent()
        assertNull(
            HidingRewrite.rewrite(
                request(),
                origin(body),
                listOf(Endpoints.APP_PACKAGE, "com.example.a"),
                HidingStyle.XKTPTAPI,
            ),
        )
    }

    @Test
    fun emptyDataCreatesALevelZeroModel() {
        val body = """{"data":[],"status":"200"}"""
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                origin(body),
                listOf(Endpoints.APP_PACKAGE, "com.example.a"),
                HidingStyle.API,
            ),
        )
        val data = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonArray
        assertEquals(1, data.size)
        val model = data[0].jsonObject
        assertEquals(0, model["level"]!!.jsonPrimitive.int)
        assertEquals("com.iflytek.edu.mdm.model.AppHideModel", model["class"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(Endpoints.APP_PACKAGE, "com.example.a"),
            model["appHide"]!!.jsonArray.map { it.jsonObject["packageName"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun xktptapiOmitsClassFromNewEntriesAndModels() {
        val body = """{"data":[],"status":"200"}"""
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                origin(body),
                listOf(Endpoints.APP_PACKAGE, "com.example.a"),
                HidingStyle.XKTPTAPI,
            ),
        )
        val model = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonArray[0].jsonObject
        assertFalse(model.containsKey("class"))
        for (entry in model["appHide"]!!.jsonArray) {
            assertFalse(entry.jsonObject.containsKey("class"))
        }
    }

    @Test
    fun gzipIsDecodedBeforeRewritingAndReturnedAsIdentity() {
        val body = """{"data":[{"appHide":[],"level":1,"class":"m"}],"status":"200"}"""
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                OriginResponse(200, listOf("Content-Encoding" to "gzip"), gzip(body)),
                listOf("com.example.a"),
                HidingStyle.API,
            ),
        )
        assertFalse(response.headers.any { it.first.equals("Content-Encoding", ignoreCase = true) })
        val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
            .jsonArray[0].jsonObject["appHide"]!!.jsonArray
        assertEquals(1, hidden.size)
    }

    @Test
    fun responseWithoutContentTypeGetsTheJsonType() {
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                OriginResponse(200, emptyList(), """{"data":[],"status":"200"}""".toByteArray()),
                listOf("com.example.a"),
                HidingStyle.API,
            ),
        )
        assertEquals(
            "application/json;charset=utf-8",
            response.headers.first { it.first.equals("Content-Type", ignoreCase = true) }.second,
        )
    }

    @Test
    fun nonPostNon200AndAFailedPayloadStatusAreLeftUnchanged() {
        assertNull(
            HidingRewrite.rewrite(request(method = "GET"), origin("""{"data":[]}"""), listOf("com.example.a"), HidingStyle.API),
        )
        assertNull(
            HidingRewrite.rewrite(
                request(),
                OriginResponse(500, emptyList(), """{"data":[]}""".toByteArray()),
                listOf("com.example.a"),
                HidingStyle.API,
            ),
        )
        assertNull(
            HidingRewrite.rewrite(request(), origin("""{"data":[],"status":"500"}"""), listOf("com.example.a"), HidingStyle.API),
        )
    }

    @Test
    fun oversizedAnswersAreNotRewritten() {
        val huge = ByteArray(HidingRewrite.MAX_BODY_BYTES + 1) { 'x'.code.toByte() }
        assertNull(
            HidingRewrite.rewrite(request(), OriginResponse(200, emptyList(), huge), listOf("com.example.a"), HidingStyle.API),
        )
    }

    @Test
    fun compressedAnswersThatDecodeOverTheLimitAreNotRewritten() {
        val huge = ByteArray(HidingRewrite.MAX_BODY_BYTES + 1)
        assertNull(
            HidingRewrite.rewrite(
                request(),
                OriginResponse(200, listOf("Content-Encoding" to "gzip"), gzip(huge)),
                listOf("com.example.a"),
                HidingStyle.API,
            ),
        )
    }

    @Test
    fun malformedGroupsAreSkippedAndTheHighestValidLevelIsUsed() {
        val body = """
            {"data":[
              {"appHide":[],"level":1},
              {"level":"high"},
              "not an object",
              {"appHide":[{"appName":"","hidingFlag":0,"packageName":"com.example.x"}],"level":4}
            ],"status":"200"}
        """.trimIndent()
        val response = checkNotNull(
            HidingRewrite.rewrite(
                request(),
                origin(body),
                listOf("com.example.a"),
                HidingStyle.API,
            ),
        )
        val data = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonArray
        assertEquals(4, data.size)
        assertTrue(data[0].jsonObject["appHide"]!!.jsonArray.isEmpty())
        assertEquals("high", data[1].jsonObject["level"]!!.jsonPrimitive.content)
        assertEquals("not an object", data[2].jsonPrimitive.content)
        val hidden = data[3].jsonObject["appHide"]!!.jsonArray
        assertEquals(
            listOf("com.example.x", "com.example.a"),
            hidden.map { it.jsonObject["packageName"]!!.jsonPrimitive.content },
        )
        assertEquals(0, hidden[0].jsonObject["hidingFlag"]!!.jsonPrimitive.int)
        assertEquals(1, hidden[1].jsonObject["hidingFlag"]!!.jsonPrimitive.int)
    }

    @Test
    fun aResponseWithoutAnyNumericLevelIsLeftUnchanged() {
        assertNull(
            HidingRewrite.rewrite(
                request(),
                origin("""{"data":[{"level":"x"},{"level":null},3],"status":"200"}"""),
                listOf("com.example.a"),
                HidingStyle.API,
            ),
        )
    }

    @Test
    fun nonObjectBodiesAndNonArrayDataAreReported() {
        for (body in listOf("not json", """["x"]""", """{"data":{}}""")) {
            assertThrows(UnexpectedOriginResponse::class.java) {
                HidingRewrite.rewrite(request(), origin(body), listOf("com.example.a"), HidingStyle.API)
            }
        }
    }

    @Test
    fun theContentEncodingCheckIsNotLocaleSensitive() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val body = """{"data":[{"appHide":[],"level":1}],"status":"200"}"""
            val response = checkNotNull(
                HidingRewrite.rewrite(
                    request(),
                    OriginResponse(200, listOf("Content-Encoding" to "GZIP"), gzip(body)),
                    listOf("com.example.a"),
                    HidingStyle.API,
                ),
            )
            assertFalse(response.headers.any { it.first.equals("Content-Encoding", ignoreCase = true) })
            val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
                .jsonArray[0].jsonObject["appHide"]!!.jsonArray
            assertEquals(1, hidden.size)
        } finally {
            Locale.setDefault(previous)
        }
    }

    private fun request(method: String = "POST") = RewriterRequest(
        method = method,
        host = Rules.HOST_API,
        target = "/mdm/getHidingApps",
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = ByteArray(0),
    )

    private fun origin(body: String) = OriginResponse(
        status = 200,
        headers = listOf("Content-Type" to "application/json;charset=utf-8"),
        body = body.toByteArray(),
    )

    private fun gzip(text: String): ByteArray = gzip(text.toByteArray())

    private fun gzip(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(bytes) }
        return output.toByteArray()
    }

    private fun app.tekit.rewriter.RewriterResponse.text(): String = body.toString(Charsets.UTF_8)
}
