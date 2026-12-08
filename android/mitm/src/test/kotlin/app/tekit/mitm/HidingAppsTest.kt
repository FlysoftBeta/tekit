package app.tekit.mitm

import app.tekit.protocol.MockEndpoint
import app.tekit.protocol.Endpoints
import java.io.ByteArrayOutputStream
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

class HidingAppsTest {
    @Test
    fun `packages go into the highest level and tekit is always included`() {
        val body = """
            {"data":[
              {"appHide":[{"appName":"A","hidingFlag":1,"packageName":"com.example.a",
                "class":"com.iflytek.edu.mdm.model.AppHide"}],"level":0,
                "class":"com.iflytek.edu.mdm.model.AppHideModel"},
              {"appHide":[],"level":2,"class":"com.iflytek.edu.mdm.model.AppHideModel"}
            ],"class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}
        """.trimIndent()
        val response = checkNotNull(HidingApps.rewrite(request(), origin(body), listOf("com.example.a", "com.example.b")))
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
    fun `an existing entry at the highest level is raised to hiding instead of duplicated`() {
        val body = buildString {
            append("""{"data":[{"appHide":[""")
            append(entry(Endpoints.APP_PACKAGE))
            append(",")
            append("""{"appName":"A","hidingFlag":0,"packageName":"com.example.a","class":"com.iflytek.edu.mdm.model.AppHide"}""")
            append("""],"level":3,"class":"com.iflytek.edu.mdm.model.AppHideModel"}],"status":"200"}""")
        }
        val response = checkNotNull(HidingApps.rewrite(request(), origin(body), listOf("com.example.a")))
        val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
            .jsonArray[0].jsonObject["appHide"]!!.jsonArray
        assertEquals(2, hidden.size)
        val example = hidden.first { it.jsonObject["packageName"]!!.jsonPrimitive.content == "com.example.a" }
        assertEquals(1, example.jsonObject["hidingFlag"]!!.jsonPrimitive.int)
        assertEquals("A", example.jsonObject["appName"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an already hidden package leaves the response unchanged`() {
        val body = buildString {
            append("""{"data":[{"appHide":[""")
            append(entry(Endpoints.APP_PACKAGE))
            append(",")
            append(entry("com.example.a"))
            append("""],"level":1,"class":"com.iflytek.edu.mdm.model.AppHideModel"}],"status":"200"}""")
        }
        assertNull(HidingApps.rewrite(request(), origin(body), listOf("com.example.a")))
    }

    @Test
    fun `empty data creates a level zero model`() {
        val body = """{"data":[],"status":"200"}"""
        val response = checkNotNull(HidingApps.rewrite(request(), origin(body), listOf("com.example.a")))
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
    fun `gzip is decoded before rewriting and returned as identity`() {
        val body = """{"data":[{"appHide":[],"level":1,"class":"m"}],"status":"200"}"""
        val response = checkNotNull(
            HidingApps.rewrite(
                request(),
                OriginResponse(200, listOf("Content-Encoding" to "gzip"), gzip(body)),
                listOf("com.example.a"),
            ),
        )
        assertFalse(response.headers.any { it.first.equals("Content-Encoding", ignoreCase = true) })
        val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
            .jsonArray[0].jsonObject["appHide"]!!.jsonArray
        assertEquals(2, hidden.size)
    }

    @Test
    fun `non post, non 200 and a failed payload status are left unchanged`() {
        assertNull(HidingApps.rewrite(request(method = "GET"), origin("""{"data":[]}"""), listOf("com.example.a")))
        assertNull(HidingApps.rewrite(request(), OriginResponse(500, emptyList(), """{"data":[]}""".toByteArray()), listOf("com.example.a")))
        assertNull(HidingApps.rewrite(request(), origin("""{"data":[],"status":"500"}"""), listOf("com.example.a")))
    }

    private fun request(method: String = "POST") = MitmRequest(
        scheme = "https",
        method = method,
        host = Endpoints.NETWORK_HOST,
        target = MockEndpoint.HIDING_APPS.path,
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = ByteArray(0),
    )

    private fun origin(body: String) = OriginResponse(
        status = 200,
        headers = listOf("Content-Type" to "application/json;charset=utf-8"),
        body = body.toByteArray(),
    )

    private fun entry(packageName: String): String =
        """{"appName":"","hidingFlag":1,"packageName":"$packageName","class":"com.iflytek.edu.mdm.model.AppHide"}"""

    private fun gzip(text: String): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(text.toByteArray()) }
        return output.toByteArray()
    }

    private fun MitmResponse.text(): String =
        body.toString(Charsets.UTF_8)

    @Test
    fun malformedOriginAnswersAreReportedNotSkipped() {
        for (body in listOf("not json", """["x"]""", """{"data":{}}""", """{"data":[{"level":"x"}],"status":"200"}""")) {
            assertThrows(UnexpectedOriginResponse::class.java) {
                HidingApps.rewrite(request(), origin(body), listOf("com.example.a"))
            }
        }
    }
}
