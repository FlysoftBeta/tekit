package app.tekit.mitm

import app.tekit.protocol.AppConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MockEndpoint
import app.tekit.protocol.MockGroup

/**
 * Routes for the OEM MDM cloud API on the device. The external boot network answers the endpoints
 * it shares with these the same way. Matching is host + path glob, first enabled match wins; any
 * request that does not match is forwarded to the origin.
 */
object BuiltinMitm {
    private const val JSON = "application/json; charset=utf-8"

    /** The network module's own responses use the compact content type the OEM clients expect. */
    private const val JSON_COMPACT = "application/json;charset=utf-8"
    private const val MDM_OK = """{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}"""
    private const val BIGDATA_OK = """{"code":200,"message":"","data":""}"""
    private const val STATUS_PATH = Endpoints.PRIVATE_API_PATH + "/status"

    /** The device role's answer to the network reachability check; the boot role answers on 44752. */
    private val DEVICE_STATUS = """{"network":"${Endpoints.NETWORK_STATUS_REQUIRED_NETWORK}","role":"device","version":1}"""

    /**
     * The device-side routes: one per [MockEndpoint], enabled by its [MockGroup], plus the network
     * status. [config] and [localAdminActive] are read per request so a settings change applies
     * without restarting the VPN; [mockBody] returns the text of a strategy/site mock asset.
     * [onLocalAdminCheck] runs when the verify-code request is served, which only happens while
     * [localAdminActive] is true.
     */
    fun routes(
        config: () -> AppConfig = { AppConfig() },
        localAdminActive: () -> Boolean = { false },
        onLocalAdminCheck: () -> Unit = {},
        mockBody: (String) -> String? = { null },
        managedPackages: () -> List<String> = { emptyList() },
    ): RouteTable = RouteTable(
        MockEndpoint.entries.map { endpoint ->
            Route(endpoint.host, endpoint.path, action(endpoint, mockBody, managedPackages, onLocalAdminCheck)) {
                enabled(endpoint, config(), localAdminActive)
            }
        } + statusRoute(),
    )

    private fun enabled(endpoint: MockEndpoint, config: AppConfig, localAdminActive: () -> Boolean): Boolean =
        when (endpoint.group) {
            MockGroup.HIDING, MockGroup.REJECT -> true
            MockGroup.TELEMETRY -> config.blockTelemetry
            MockGroup.LOCAL_POLICY -> config.useLocalPolicy && config.localPolicy.enabled(endpoint)
            MockGroup.LOCAL_ADMIN -> localAdminActive()
        }

    private fun action(
        endpoint: MockEndpoint,
        mockBody: (String) -> String?,
        managedPackages: () -> List<String>,
        onLocalAdminCheck: () -> Unit,
    ): RouteAction = when (endpoint) {
        MockEndpoint.CHECK_CODE -> RouteAction.Handler("checkCode") { _ ->
            onLocalAdminCheck()
            textResponse(200, MDM_OK, JSON)
        }
        MockEndpoint.SEND_MESSAGE,
        MockEndpoint.INSERT_VIOLATION_RECORD,
        MockEndpoint.UPLOAD_VIOLATION,
        -> RouteAction.Mock(200, JSON, MDM_OK)
        MockEndpoint.DCP_UPLOAD -> RouteAction.Mock(200, JSON, BIGDATA_OK)
        MockEndpoint.QUERY_APPLICATION -> RouteAction.Reject
        MockEndpoint.HIDING_APPS -> RouteAction.Rewrite("getHidingApps") { request, origin ->
            HidingApps.rewrite(request, origin, managedPackages())
        }
        MockEndpoint.XKTPTAPI_HIDING_APPS,
        MockEndpoint.XKTPTAPI_SMDM_HIDING_APPS,
        -> RouteAction.Rewrite("xktptapiHidingApps") { request, origin ->
            XktptapiHidingApps.rewrite(request, origin, managedPackages())
        }
        MockEndpoint.TEA_MANAGE -> assetMock("teamanage.json", mockBody)
        MockEndpoint.USER_STRATEGY -> assetMock("user.json", mockBody)
        MockEndpoint.DEV_STRATEGY -> assetMock("dev.json", mockBody)
        MockEndpoint.WOB_SITE -> assetMock("wob.json", mockBody)
        MockEndpoint.APP_SITE -> assetMock("appsite.json", mockBody)
    }

    /** Served from `assets/mock`; a missing asset lets the request reach the origin. */
    private fun assetMock(asset: String, mockBody: (String) -> String?) =
        RouteAction.Handler("mock:$asset") { _ ->
            mockBody(asset)?.let { textResponse(200, it, JSON_COMPACT) }
        }

    private fun statusRoute() = Route(
        Endpoints.NETWORK_HOST,
        STATUS_PATH,
        RouteAction.Handler("networkStatus") { request ->
            if (request.method == "GET") {
                textResponse(200, DEVICE_STATUS, JSON_COMPACT)
            } else {
                textResponse(405, "Method Not Allowed")
            }
        },
    )
}
