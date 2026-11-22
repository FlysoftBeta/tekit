package app.tekit.mitm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinMitmTest {
    @Test
    fun mdmControlRoutesMatchThePrototype() {
        val routes = BuiltinMitm.routes { false }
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
    fun applicationQueryIsRejectedWhileTheUpdateWindowIsClosed() {
        val handler = BuiltinMitm.routes { false }.queryHandler()
        assertEquals(403, handler.rejectStatus(""))
        assertEquals(403, handler.rejectStatus("app=1&page=0"))
        assertEquals(403, handler.rejectStatus("userId=10"))
    }

    @Test
    fun applicationQueryPassesThroughOnlyWithoutAUserIdFieldInAnOpenWindow() {
        val handler = BuiltinMitm.routes { true }.queryHandler()
        assertNull(handler.handle(query("")))
        assertNull(handler.handle(query("app=1&page=0")))
        assertNull(handler.handle(query("myuserId=10")))
        assertEquals(403, handler.rejectStatus("userId=10"))
        assertEquals(403, handler.rejectStatus("userId"))
        assertEquals(403, handler.rejectStatus("userId="))
        assertEquals(403, handler.rejectStatus("app=1&userId=10&page=0"))
        assertEquals(403, handler.rejectStatus("user%49d=10"))
    }

    @Test
    fun apkHostBecomesPartOfTheRoutes() {
        val routes = BuiltinMitm.withApk("api.changyan.com", "/tekit/apk/", ApkFiles { null }) { false }
        assertTrue("api.changyan.com" in routes.hostPatterns)
        val action = routes.match("api.changyan.com", "/tekit/apk/${"a".repeat(32)}.apk")
        assertTrue(action is RouteAction.Handler)
    }

    private fun RouteTable.queryHandler(): RouteAction.Handler =
        match("api.changyan.com", "/mdm/dev/queryApplicationByConditionV7") as RouteAction.Handler

    private fun RouteAction.Handler.rejectStatus(body: String): Int = checkNotNull(handle(query(body))).status

    private fun query(body: String): MitmRequest = MitmRequest(
        scheme = "https",
        method = "POST",
        host = "api.changyan.com",
        target = "/mdm/dev/queryApplicationByConditionV7",
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = body.toByteArray(),
    )
}
