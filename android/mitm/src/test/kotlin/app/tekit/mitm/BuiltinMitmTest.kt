package app.tekit.mitm

import app.tekit.protocol.MockToggles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinMitmTest {
    @Test
    fun mdmControlRoutesMatchThePrototype() {
        val routes = BuiltinMitm.routes()
        for (path in listOf(
            "/mdm/sendMessageV3",
            "/mdm/checkCodeV3",
            "/mdm/dev/insertViolationRecord",
            "/mdm/uploadViolationV4",
        )) {
            val action = routes.match("api.changyan.com", path) as RouteAction.Mock
            assertEquals(200, action.status)
            assertTrue(action.body.contains("\"status\":\"200\""))
            assertEquals("application/json; charset=utf-8", action.contentType)
        }
        val bigdata = routes.match("dcp.changyan.com", "/dcp-upload/upload") as RouteAction.Mock
        assertTrue(bigdata.body.contains("\"code\":200"))
        assertEquals(RouteAction.Passthrough, routes.match("api.changyan.com", "/mdm/other"))
        assertEquals(RouteAction.Passthrough, routes.match("example.com", "/mdm/sendMessageV3"))
    }

    @Test
    fun deviceStatusRouteAnswersTheReachabilityCheck() {
        val handler = BuiltinMitm.routes().statusHandler()
        val response = checkNotNull(handler.handle(statusRequest("GET")))
        assertEquals(200, response.status)
        assertEquals("application/json;charset=utf-8", response.header("Content-Type"))
        assertEquals("""{"network":"tekit","role":"device","version":1}""", response.bodyText())
        assertEquals(405, checkNotNull(handler.handle(statusRequest("POST"))).status)
    }

    @Test
    fun mockEndpointsFollowTheirToggles() {
        val routes = BuiltinMitm.routes(mockBody = { asset -> "BODY:$asset" })
        for ((path, asset) in MOCK_PATHS) {
            val response = checkNotNull(routes.mockHandler(path).handle(request(path)))
            assertEquals(200, response.status)
            assertEquals("application/json;charset=utf-8", response.header("Content-Type"))
            assertEquals("BODY:$asset", response.bodyText())
        }
        // A disabled toggle falls through to the origin; the route hands the request to the origin.
        assertNull(
            BuiltinMitm.routes(mocks = { MockToggles(teaManage = false) }, mockBody = { "BODY" })
                .mockHandler("/mdm/teaManage/getTeaManageData")
                .handle(request("/mdm/teaManage/getTeaManageData")),
        )
        assertNull(
            BuiltinMitm.routes(mocks = { MockToggles(appSite = false) }, mockBody = { "BODY" })
                .mockHandler("/mdm/site/getAppSiteV1")
                .handle(request("/mdm/site/getAppSiteV1")),
        )
        // A mock that is on but has no body falls through to the origin instead of answering empty.
        assertNull(BuiltinMitm.routes().mockHandler("/mdm/getUserStrategyListV4").handle(request("/mdm/getUserStrategyListV4")))
    }

    @Test
    fun applicationQueryIsAlwaysRejectedAndRecorded() {
        val recorded = mutableListOf<String>()
        val handler = BuiltinMitm.routes(v7Recorder = { recorded += String(it) })
            .queryHandler()
        assertEquals(403, checkNotNull(handler.handle(query("app=1&page=0"))).status)
        assertEquals(403, checkNotNull(handler.handle(query("userId=10"))).status)
        assertEquals(listOf("app=1&page=0", "userId=10"), recorded)
    }

    @Test
    fun apkHostBecomesPartOfTheRoutes() {
        val routes = BuiltinMitm.withApk("api.changyan.com", "/tekit/apk/", ApkFiles { null })
        assertTrue("api.changyan.com" in routes.hostPatterns)
        val action = routes.match("api.changyan.com", "/tekit/apk/${"a".repeat(32)}.apk")
        assertTrue(action is RouteAction.Handler)
    }

    private fun RouteTable.statusHandler(): RouteAction.Handler =
        match("api.changyan.com", "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status") as RouteAction.Handler

    private fun RouteTable.mockHandler(path: String): RouteAction.Handler =
        match("api.changyan.com", path) as RouteAction.Handler

    private fun RouteTable.queryHandler(): RouteAction.Handler =
        match("api.changyan.com", "/mdm/dev/queryApplicationByConditionV7") as RouteAction.Handler

    private fun request(path: String): MitmRequest = MitmRequest(
        scheme = "https",
        method = "POST",
        host = "api.changyan.com",
        target = path,
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = ByteArray(0),
    )

    private fun statusRequest(method: String): MitmRequest = MitmRequest(
        scheme = "https",
        method = method,
        host = "api.changyan.com",
        target = "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status",
        headers = emptyList(),
        body = ByteArray(0),
    )

    private fun query(body: String): MitmRequest = MitmRequest(
        scheme = "https",
        method = "POST",
        host = "api.changyan.com",
        target = "/mdm/dev/queryApplicationByConditionV7",
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = body.toByteArray(),
    )

    private companion object {
        val MOCK_PATHS = listOf(
            "/mdm/teaManage/getTeaManageData" to "teamanage.json",
            "/mdm/getUserStrategyListV4" to "user.json",
            "/mdm/getDevStrategyListV4" to "dev.json",
            "/mdm/site/getLatestWOBSiteListV6" to "wob.json",
            "/mdm/site/getAppSiteV1" to "appsite.json",
        )
    }
}

/** Test-only access to a buffered response body and headers. */
private fun MitmResponse.header(name: String): String? = headers.firstOrNull { it.first.equals(name, true) }?.second

private fun MitmResponse.bodyText(): String {
    val output = java.io.ByteArrayOutputStream()
    writeBodyTo(output)
    return output.toString(Charsets.UTF_8.name())
}
