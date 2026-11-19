package app.tekit.mitm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinMitmTest {
    @Test
    fun mdmControlRoutesMatchThePrototype() {
        val routes = BuiltinMitm.routes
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
        assertEquals(
            RouteAction.Reject,
            routes.match("api.changyan.com", "/mdm/dev/queryApplicationByConditionV7"),
        )
        val bigdata = routes.match("dcp.changyan.com", "/dcp-upload/upload") as RouteAction.Mock
        assertTrue(bigdata.body.contains("\"code\":200"))
        assertEquals(RouteAction.Passthrough, routes.match("api.changyan.com", "/mdm/other"))
        assertEquals(RouteAction.Passthrough, routes.match("example.com", "/mdm/sendMessageV3"))
    }

    @Test
    fun apkHostBecomesPartOfTheRoutes() {
        val routes = BuiltinMitm.withApk("api.changyan.com", "/tekit/apk/", ApkFiles { null })
        assertTrue("api.changyan.com" in routes.hostPatterns)
        val action = routes.match("api.changyan.com", "/tekit/apk/${"a".repeat(32)}.apk")
        assertTrue(action is RouteAction.Handler)
    }
}
