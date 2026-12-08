package app.tekit.mitm

import app.tekit.protocol.MockEndpoint
import app.tekit.protocol.Endpoints
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XktptapiHidingAppsTest {
    @Test
    fun `packages go into the highest level without class fields`() {
        val body = """
            {"status":"200","data":[
              {"level":0,"appHide":[{"appName":"A","packageName":"com.example.a","hidingFlag":1}]},
              {"level":2,"appHide":[]}
            ]}
        """.trimIndent()
        val response = checkNotNull(
            XktptapiHidingApps.rewrite(request(), origin(body), listOf("com.example.a", "com.example.b")),
        )
        val root = Json.parseToJsonElement(response.text()).jsonObject
        val data = root["data"]!!.jsonArray
        assertEquals(2, data.size)
        val highest = data[1].jsonObject
        assertEquals(2, highest["level"]!!.jsonPrimitive.int)
        assertFalse(highest.containsKey("class"))
        val hidden = highest["appHide"]!!.jsonArray
        assertEquals(
            listOf(Endpoints.APP_PACKAGE, "com.example.a", "com.example.b"),
            hidden.map { it.jsonObject["packageName"]!!.jsonPrimitive.content },
        )
        for (entry in hidden) {
            val item = entry.jsonObject
            assertEquals("", item["appName"]!!.jsonPrimitive.content)
            assertEquals(1, item["hidingFlag"]!!.jsonPrimitive.int)
            assertFalse(item.containsKey("class"))
        }
        assertTrue(response.headers.none { it.first.equals("Content-Encoding", ignoreCase = true) })
    }

    @Test
    fun `empty data creates a level zero model without class fields`() {
        val response = checkNotNull(
            XktptapiHidingApps.rewrite(request(), origin("""{"status":"200","data":[]}"""), listOf("com.example.a")),
        )
        val model = Json.parseToJsonElement(response.text()).jsonObject["data"]!!.jsonArray[0].jsonObject
        assertEquals(0, model["level"]!!.jsonPrimitive.int)
        assertFalse(model.containsKey("class"))
        assertEquals(
            listOf(Endpoints.APP_PACKAGE, "com.example.a"),
            model["appHide"]!!.jsonArray.map { it.jsonObject["packageName"]!!.jsonPrimitive.content },
        )
        for (entry in model["appHide"]!!.jsonArray) {
            assertFalse(entry.jsonObject.containsKey("class"))
        }
    }

    @Test
    fun `an existing entry is raised to hiding without adding fields`() {
        val body = """{"status":"200","data":[{"level":0,"appHide":[{"appName":"A","packageName":"com.example.a","hidingFlag":0}]}]}"""
        val response = checkNotNull(XktptapiHidingApps.rewrite(request(), origin(body), listOf("com.example.a")))
        val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
            .jsonArray[0].jsonObject["appHide"]!!.jsonArray
        assertEquals(2, hidden.size)
        val example = hidden.first { it.jsonObject["packageName"]!!.jsonPrimitive.content == "com.example.a" }
        assertEquals(1, example.jsonObject["hidingFlag"]!!.jsonPrimitive.int)
        assertFalse(example.jsonObject.containsKey("class"))
    }

    @Test
    fun `gzip is decoded before rewriting`() {
        val body = """{"status":"200","data":[{"level":1,"appHide":[]}]}"""
        val compressed = ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { it.write(body.toByteArray()) }
        }.toByteArray()
        val response = checkNotNull(
            XktptapiHidingApps.rewrite(
                request(),
                OriginResponse(200, listOf("Content-Encoding" to "gzip"), compressed),
                listOf("com.example.a"),
            ),
        )
        assertFalse(response.headers.any { it.first.equals("Content-Encoding", ignoreCase = true) })
        val hidden = Json.parseToJsonElement(response.text()).jsonObject["data"]!!
            .jsonArray[0].jsonObject["appHide"]!!.jsonArray
        assertEquals(2, hidden.size)
    }

    @Test
    fun `non post and non 200 are left unchanged`() {
        assertNull(XktptapiHidingApps.rewrite(request(method = "GET"), origin("""{"data":[]}"""), emptyList()))
        assertNull(XktptapiHidingApps.rewrite(request(), OriginResponse(500, emptyList(), ByteArray(0)), emptyList()))
    }

    private fun request(method: String = "POST") = MitmRequest(
        scheme = "https",
        method = method,
        host = "xktptapi.changyan.com",
        target = MockEndpoint.XKTPTAPI_SMDM_HIDING_APPS.path,
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = ByteArray(0),
    )

    private fun origin(body: String) = OriginResponse(
        status = 200,
        headers = listOf("Content-Type" to "application/json;charset=utf-8"),
        body = body.toByteArray(),
    )

    private fun MitmResponse.text(): String =
        body.toString(Charsets.UTF_8)
}
