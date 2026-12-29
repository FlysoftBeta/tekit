package app.tekit.rewriter.rules

import app.tekit.protocol.Endpoints
import app.tekit.rewriter.LocalPolicy
import app.tekit.rewriter.OriginResponse
import app.tekit.rewriter.RewriterPolicy
import app.tekit.rewriter.RewriterRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    @Test
    fun localPolicyAssetsFollowTheMasterAndPerEndpointSwitches() {
        val assets = MapMockAssets(
            mapOf(
                "teamanage.json" to "TEAM".toByteArray(),
                "user.json" to "USER".toByteArray(),
            ),
        )
        val table = Rules.create(
            {
                RewriterPolicy(
                    useLocalPolicy = true,
                    localPolicy = LocalPolicy(teaManage = true),
                )
            },
            assets,
        )

        val teamManage = table.handler("/mdm/teaManage/getTeaManageData")
        val response = checkNotNull(teamManage.handle(request("/mdm/teaManage/getTeaManageData")))
        assertEquals(200, response.status)
        assertEquals("application/json;charset=utf-8", response.header("Content-Type"))
        assertEquals("TEAM", response.body.toString(Charsets.UTF_8))

        assertEquals(RouteAction.Passthrough, table.match(Rules.HOST_API, "/mdm/getUserStrategyListV4"))
    }

    @Test
    fun theMasterSwitchTurnsEveryAssetRouteOff() {
        val table = Rules.create({ RewriterPolicy(useLocalPolicy = false) }, MapMockAssets(emptyMap()))
        for (path in LOCAL_POLICY_PATHS) {
            assertEquals(path, RouteAction.Passthrough, table.match(Rules.HOST_API, path))
        }
    }

    @Test
    fun aMissingAssetFallsThroughToTheOrigin() {
        val table = Rules.create(
            { RewriterPolicy(useLocalPolicy = true, localPolicy = LocalPolicy(teaManage = true)) },
            MapMockAssets(emptyMap()),
        )
        assertNull(table.handler("/mdm/teaManage/getTeaManageData").handle(request("/mdm/teaManage/getTeaManageData")))
    }

    @Test
    fun telemetryFollowsBlockTelemetry() {
        val off = Rules.create({ RewriterPolicy(blockTelemetry = false) }, MapMockAssets(emptyMap()))
        for (path in listOf("/mdm/dev/insertViolationRecord", "/mdm/uploadViolationV4")) {
            assertEquals(RouteAction.Passthrough, off.match(Rules.HOST_API, path))
        }
        assertEquals(
            RouteAction.Passthrough,
            off.match(Rules.HOST_API, "/tablet/v2/device/metricReport"),
        )
        assertEquals(RouteAction.Passthrough, off.match(Rules.HOST_DCP, "/dcp-upload/upload"))
        assertEquals(RouteAction.Passthrough, off.match(Rules.HOST_CSMP, "/admin/v3/log/upload"))

        val on = Rules.create({ RewriterPolicy(blockTelemetry = true) }, MapMockAssets(emptyMap()))
        for (path in listOf("/mdm/dev/insertViolationRecord", "/mdm/uploadViolationV4")) {
            val mock = on.match(Rules.HOST_API, path) as RouteAction.Mock
            assertEquals(200, mock.status)
            assertEquals("application/json;charset=utf-8", mock.contentType)
            assertTrue(mock.body.toString(Charsets.UTF_8).contains("\"status\":\"200\""))
        }
        val dcp = on.match(Rules.HOST_DCP, "/dcp-upload/upload") as RouteAction.Mock
        assertTrue(dcp.body.toString(Charsets.UTF_8).contains("\"code\":200"))
        val csmp = on.match(Rules.HOST_CSMP, "/admin/v3/log/upload") as RouteAction.Mock
        assertEquals(200, csmp.status)
        assertEquals("application/json;charset=utf-8", csmp.contentType)
        assertEquals(
            """{"code":0,"message":"success","traceId":"TRACE_ID","data":""}""",
            csmp.body.toString(Charsets.UTF_8),
        )
        val metric = on.match(Rules.HOST_API, "/tablet/v2/device/metricReport") as RouteAction.Mock
        assertEquals(200, metric.status)
        assertEquals("application/json;charset=utf-8", metric.contentType)
        assertEquals(
            """{"code":200,"msg":"success","data":"{\"batchResult\":\"OK\",\"groups\":[]}"}""",
            metric.body.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun applicationQueryIsRejectedWithAndWithoutQuery() {
        val table = Rules.create({ RewriterPolicy() }, MapMockAssets(emptyMap()))
        assertEquals(RouteAction.Reject, table.match(Rules.HOST_API, "/mdm/dev/queryApplicationByConditionV7"))
        assertEquals(
            RouteAction.Reject,
            table.match(Rules.HOST_API, "/mdm/dev/queryApplicationByConditionV7?app=1&page=0"),
        )
    }

    @Test
    fun localAdminRoutesFollowThePolicyAndCheckCodeClosesTheWindow() {
        var active = false
        var served = 0
        val table = Rules.create({ RewriterPolicy(localAdmin = active) }, MapMockAssets(emptyMap())) {
            served++
            active = false
        }
        assertEquals(RouteAction.Passthrough, table.match(Rules.HOST_API, "/mdm/sendMessageV3"))
        assertEquals(RouteAction.Passthrough, table.match(Rules.HOST_API, "/mdm/checkCodeV3"))

        active = true
        val send = table.match(Rules.HOST_API, "/mdm/sendMessageV3") as RouteAction.Mock
        assertEquals(200, send.status)
        assertTrue(send.body.toString(Charsets.UTF_8).contains("\"status\":\"200\""))

        val check = table.match(Rules.HOST_API, "/mdm/checkCodeV3") as RouteAction.Handler
        assertEquals(200, checkNotNull(check.handle(request("/mdm/checkCodeV3"))).status)
        assertEquals(1, served)
        assertFalse(active)
        assertEquals(RouteAction.Passthrough, table.match(Rules.HOST_API, "/mdm/checkCodeV3"))
        assertEquals(RouteAction.Passthrough, table.match(Rules.HOST_API, "/mdm/sendMessageV3"))
    }

    @Test
    fun thePolicyFlagCanKeepLocalAdminOn() {
        val table = Rules.create({ RewriterPolicy(localAdmin = true) }, MapMockAssets(emptyMap()))
        assertTrue(table.match(Rules.HOST_API, "/mdm/sendMessageV3") is RouteAction.Mock)
        assertTrue(table.match(Rules.HOST_API, "/mdm/checkCodeV3") is RouteAction.Handler)
    }

    @Test
    fun loginWayRewriteIsAlwaysOnAndSetsTheField() {
        val table = Rules.create({ RewriterPolicy() }, MapMockAssets(emptyMap()))
        val rewrite = table.match(Rules.HOST_API, "/mdm/loginWayV3?query=1") as RouteAction.Rewrite
        val origin = OriginResponse(
            200,
            listOf("Content-Type" to "application/json"),
            """{"data":{},"status":"500"}""".toByteArray(),
        )
        val response = checkNotNull(rewrite.rewrite(request("/mdm/loginWayV3"), origin))
        val data = Json.parseToJsonElement(response.body.toString(Charsets.UTF_8))
            .jsonObject["data"]!!.jsonObject
        assertEquals(1, data["isMessageLogin"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun hidingRoutesAreAlwaysOnAndIncludeTekit() {
        val table = Rules.create(
            { RewriterPolicy(hiddenPackages = listOf("com.example.a")) },
            MapMockAssets(emptyMap()),
        )
        for ((host, path) in listOf(
            Rules.HOST_API to "/mdm/getHidingApps",
            Rules.HOST_XKTPTAPI to "/mdm/getHidingApps",
            Rules.HOST_XKTPTAPI to "/smdm/getHidingApps",
        )) {
            val rewrite = table.match(host, path) as RouteAction.Rewrite
            val origin = OriginResponse(
                200,
                listOf("Content-Type" to "application/json"),
                """{"data":[{"appHide":[],"level":1}],"status":"200"}""".toByteArray(),
            )
            val response = checkNotNull(rewrite.rewrite(request(path), origin))
            val hidden = Json.parseToJsonElement(response.body.toString(Charsets.UTF_8))
                .jsonObject["data"]!!.jsonArray[0].jsonObject["appHide"]!!.jsonArray
            val packages = hidden.map { it.jsonObject["packageName"]!!.jsonPrimitive.content }
            assertTrue(packages.contains(Endpoints.APP_PACKAGE))
            assertTrue(packages.contains("com.example.a"))
        }
    }

    @Test
    fun hostPatternsCoverEveryRouteHost() {
        val table = Rules.create({ RewriterPolicy() }, MapMockAssets(emptyMap()))
        assertEquals(
            setOf(Rules.HOST_API, Rules.HOST_XKTPTAPI, Rules.HOST_DCP, Rules.HOST_CSMP),
            table.hostPatterns.toSet(),
        )
    }

    private fun RuleTable.handler(path: String): RouteAction.Handler =
        match(Rules.HOST_API, path) as RouteAction.Handler

    private fun request(path: String): RewriterRequest = RewriterRequest(
        method = "POST",
        host = Rules.HOST_API,
        target = path,
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded"),
        body = ByteArray(0),
    )

    private fun app.tekit.rewriter.RewriterResponse.header(name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    private companion object {
        val LOCAL_POLICY_PATHS = listOf(
            "/mdm/teaManage/getTeaManageData",
            "/mdm/getUserStrategyListV4",
            "/mdm/getDevStrategyListV4",
            "/mdm/site/getLatestWOBSiteListV6",
            "/mdm/site/getAppSiteV1",
        )
    }
}
