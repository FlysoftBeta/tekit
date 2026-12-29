package app.tekit.rewriter.rules

import app.tekit.protocol.Endpoints
import app.tekit.rewriter.LocalPolicy
import app.tekit.rewriter.RewriterPolicy
import app.tekit.rewriter.RewriterResponse

/**
 * The built-in routes for the OEM MDM cloud API. They are read against the current
 * [RewriterPolicy] on every request: telemetry follows `blockTelemetry`, the asset routes follow
 * `useLocalPolicy` and their own switch, the login-way, hiding and rejection routes are always on,
 * and the two local-admin routes exist only while [RewriterPolicy.localAdmin] is true.
 */
object Rules {
    const val HOST_API = "api.changyan.com"
    const val HOST_XKTPTAPI = "xktptapi.changyan.com"
    const val HOST_DCP = "dcp.changyan.com"
    const val HOST_CSMP = "csmp.changyan.cn"

    private const val JSON_CONTENT_TYPE = "application/json;charset=utf-8"
    private const val MDM_OK = """{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}"""
    private const val DCP_OK = """{"code":200,"message":"","data":""}"""
    private const val CSMP_OK = """{"code":0,"message":"success","traceId":"TRACE_ID","data":""}"""
    private const val METRIC_REPORT_OK =
        """{"code":200,"msg":"success","data":"{\"batchResult\":\"OK\",\"groups\":[]}"}"""

    private class PolicyEndpoint(
        val path: String,
        val asset: String,
        val enabled: (LocalPolicy) -> Boolean,
    )

    private val policyEndpoints = listOf(
        PolicyEndpoint("/mdm/teaManage/getTeaManageData", "teamanage.json") { it.teaManage },
        PolicyEndpoint("/mdm/getUserStrategyListV4", "user.json") { it.userStrategy },
        PolicyEndpoint("/mdm/getDevStrategyListV4", "dev.json") { it.devStrategy },
        PolicyEndpoint("/mdm/site/getLatestWOBSiteListV6", "wob.json") { it.wobSite },
        PolicyEndpoint("/mdm/site/getAppSiteV1", "appsite.json") { it.appSite },
    )

    /** The file names the VPN/App must supply through [MockAssets]. */
    val assetNames: List<String> = policyEndpoints.map { it.asset }

    /**
     * Builds the whole device-side table. [onCheckServed] is called when the verify-code route is
     * served; the publisher uses it to close its local-admin window, since the answer is the
     * window's last use.
     */
    fun create(
        policy: () -> RewriterPolicy,
        assets: MockAssets,
        onCheckServed: () -> Unit = {},
    ): RuleTable = RuleTable(buildRoutes(policy, assets, onCheckServed))

    private fun buildRoutes(
        policy: () -> RewriterPolicy,
        assets: MockAssets,
        onCheckServed: () -> Unit,
    ): List<Route> = buildList {
        for (endpoint in policyEndpoints) {
            add(
                Route(HOST_API, endpoint.path, assetResponse(endpoint.asset, assets)) {
                    val snapshot = policy()
                    snapshot.useLocalPolicy && endpoint.enabled(snapshot.localPolicy)
                },
            )
        }

        add(Route(HOST_API, "/mdm/checkCodeV3", checkCodeResponse(onCheckServed)) { policy().localAdmin })
        add(Route(HOST_API, "/mdm/sendMessageV3", mdmOkResponse) { policy().localAdmin })

        for (path in listOf("/mdm/dev/insertViolationRecord", "/mdm/uploadViolationV4")) {
            add(
                Route(HOST_API, path, mdmOkResponse) {
                    policy().blockTelemetry
                },
            )
        }
        add(
            Route(HOST_API, "/tablet/v2/device/metricReport", metricReportOkResponse) {
                policy().blockTelemetry
            },
        )
        add(
            Route(HOST_DCP, "/dcp-upload/upload", dcpOkResponse) {
                policy().blockTelemetry
            },
        )
        add(
            Route(HOST_CSMP, "/admin/v3/log/upload", csmpOkResponse) {
                policy().blockTelemetry
            },
        )

        add(Route(HOST_API, "/mdm/dev/queryApplicationByConditionV7", RouteAction.Reject))

        add(
            Route(HOST_API, "/mdm/loginWayV3", RouteAction.Rewrite("loginWayV3") { request, origin ->
                LoginWayRewrite.rewrite(request, origin)
            }),
        )

        add(hidingRoute(HOST_API, "/mdm/getHidingApps", HidingStyle.API, policy))
        add(hidingRoute(HOST_XKTPTAPI, "/mdm/getHidingApps", HidingStyle.XKTPTAPI, policy))
        add(hidingRoute(HOST_XKTPTAPI, "/smdm/getHidingApps", HidingStyle.XKTPTAPI, policy))
    }

    private val mdmOkResponse = RouteAction.Mock(200, JSON_CONTENT_TYPE, MDM_OK.toByteArray())
    private val dcpOkResponse = RouteAction.Mock(200, JSON_CONTENT_TYPE, DCP_OK.toByteArray())
    private val csmpOkResponse = RouteAction.Mock(200, JSON_CONTENT_TYPE, CSMP_OK.toByteArray())
    private val metricReportOkResponse =
        RouteAction.Mock(200, JSON_CONTENT_TYPE, METRIC_REPORT_OK.toByteArray())

    /** Served from the supplied assets; a missing asset lets the request reach the origin. */
    private fun assetResponse(asset: String, assets: MockAssets) =
        RouteAction.Handler("mock:$asset") { _ ->
            assets.asset(asset)?.let {
                RewriterResponse(200, listOf("Content-Type" to JSON_CONTENT_TYPE), it)
            }
        }

    private fun checkCodeResponse(onCheckServed: () -> Unit) =
        RouteAction.Handler("checkCode") { _ ->
            // The window covers the login's send-message; the verify-code answer is its last use.
            onCheckServed()
            mdmOkResponseBody()
        }

    private fun mdmOkResponseBody(): RewriterResponse = jsonResponse(MDM_OK)

    private fun jsonResponse(body: String): RewriterResponse =
        RewriterResponse(200, listOf("Content-Type" to JSON_CONTENT_TYPE), body.toByteArray())

    private fun hidingRoute(
        host: String,
        path: String,
        style: HidingStyle,
        policy: () -> RewriterPolicy,
    ): Route = Route(
        host,
        path,
        RouteAction.Rewrite("getHidingApps") { request, origin ->
            HidingRewrite.rewrite(request, origin, hiddenPackages(policy), style)
        },
    )

    /** The product hiding set: tekit itself plus the managed and pending packages. */
    private fun hiddenPackages(policy: () -> RewriterPolicy): List<String> = buildList {
        add(Endpoints.APP_PACKAGE)
        addAll(policy().hiddenPackages)
    }.map(String::trim).filter(String::isNotEmpty).distinct()
}
