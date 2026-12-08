package app.tekit.mitm

import app.tekit.protocol.MockEndpoint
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
        // A disabled toggle does not match, so the request reaches the origin.
        val off = BuiltinMitm.routes(mocks = { MockToggles(teaManage = false) }, mockBody = { "BODY" })
        assertEquals(RouteAction.Passthrough, off.match("api.changyan.com", "/mdm/teaManage/getTeaManageData"))
        assertTrue(off.match("api.changyan.com", "/mdm/site/getAppSiteV1") is RouteAction.Handler)
        // A mock that is on but has no body falls through to the origin instead of answering empty.
        assertNull(BuiltinMitm.routes().mockHandler("/mdm/getUserStrategyListV4").handle(request("/mdm/getUserStrategyListV4")))
    }

    @Test
    fun hidingAppsIsRewrittenAtTheOrigin() {
        val routes = BuiltinMitm.routes(managedPackages = { listOf("com.example.a") })
        assertTrue(routes.match("api.changyan.com", MockEndpoint.HIDING_APPS.path) is RouteAction.Rewrite)
        for (path in listOf(MockEndpoint.XKTPTAPI_HIDING_APPS.path, MockEndpoint.XKTPTAPI_SMDM_HIDING_APPS.path)) {
            assertTrue(routes.match("xktptapi.changyan.com", path) is RouteAction.Rewrite)
        }
        assertTrue("xktptapi.changyan.com" in routes.hostPatterns)
        assertTrue(routes.match("api.changyan.com", MockEndpoint.XKTPTAPI_SMDM_HIDING_APPS.path) !is RouteAction.Rewrite)
    }

    @Test
    fun everyEndpointFollowsItsToggle() {
        for (endpoint in MockEndpoint.entries) {
            val on = BuiltinMitm.routes()
            val off = BuiltinMitm.routes(mocks = { endpoint.toggle(MockToggles(), false) })
            assertTrue(endpoint.name, on.match(endpoint.host, endpoint.path) != RouteAction.Passthrough)
            assertEquals(endpoint.name, RouteAction.Passthrough, off.match(endpoint.host, endpoint.path))
            assertTrue(endpoint.host.lowercase() in on.hostPatterns)
        }
        // The status API is not switchable.
        val allOff = MockEndpoint.entries.fold(MockToggles()) { toggles, endpoint -> endpoint.toggle(toggles, false) }
        assertEquals(405, checkNotNull(BuiltinMitm.routes(mocks = { allOff }).statusHandler().handle(statusRequest("POST"))).status)
    }

    @Test
    fun applicationQueryIsRejected() {
        val routes = BuiltinMitm.routes()
        assertEquals(RouteAction.Reject, routes.match("api.changyan.com", "/mdm/dev/queryApplicationByConditionV7"))
        assertEquals(
            RouteAction.Reject,
            routes.match("api.changyan.com", "/mdm/dev/queryApplicationByConditionV7?app=1&page=0"),
        )
    }

    private fun RouteTable.statusHandler(): RouteAction.Handler =
        match("api.changyan.com", "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status") as RouteAction.Handler

    private fun RouteTable.mockHandler(path: String): RouteAction.Handler =
        match("api.changyan.com", path) as RouteAction.Handler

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

private fun MitmResponse.bodyText(): String = body.toString(Charsets.UTF_8)
