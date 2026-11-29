package app.tekit.mitm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MockToggles
import app.tekit.protocol.RpcException
import java.io.File

/**
 * Routes for the OEM MDM cloud API. They are shared by the external boot network and by the VPN
 * MITM, so both phases answer the same way. Matching is host + path glob, first match wins; any
 * request that does not match is forwarded to the origin.
 */
object BuiltinMitm {
    private const val JSON = "application/json; charset=utf-8"

    /** The network module's own responses use the compact content type the OEM clients expect. */
    private const val JSON_COMPACT = "application/json;charset=utf-8"
    private const val MDM_OK = """{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}"""
    private const val BIGDATA_OK = """{"code":200,"message":"","data":""}"""
    private const val MDM_HOST = Endpoints.NETWORK_HOST
    private const val XKTPTAPI_HOST = "xktptapi.changyan.com"
    private const val QUERY_APPLICATION_PATH = "/mdm/dev/queryApplicationByConditionV7"
    private const val STATUS_PATH = Endpoints.PRIVATE_API_PATH + "/status"

    /** The device role's answer to the network reachability check; the boot role answers on 44752. */
    private val DEVICE_STATUS = """{"network":"${Endpoints.NETWORK_STATUS_REQUIRED_NETWORK}","role":"device","version":1}"""

    /**
     * The fixed mock endpoints. Each one is served from `assets/mock` on the device while its
     * toggle is on; a toggle that is off lets the request reach the origin.
     */
    private data class MockEndpoint(
        val path: String,
        val asset: String,
        val enabled: (MockToggles) -> Boolean,
    )

    private val MOCK_ENDPOINTS = listOf(
        MockEndpoint("/mdm/teaManage/getTeaManageData", "teamanage.json", MockToggles::teaManage),
        MockEndpoint("/mdm/getUserStrategyListV4", "user.json", MockToggles::userStrategy),
        MockEndpoint("/mdm/getDevStrategyListV4", "dev.json", MockToggles::devStrategy),
        MockEndpoint("/mdm/site/getLatestWOBSiteListV6", "wob.json", MockToggles::wobSite),
        MockEndpoint("/mdm/site/getAppSiteV1", "appsite.json", MockToggles::appSite),
    )

    /**
     * The device-side routes. [mocks] is read per request so a settings change applies without
     * restarting the VPN, and [mockBody] returns a mock asset's text.
     */
    fun routes(
        mocks: () -> MockToggles = { MockToggles() },
        mockBody: (String) -> String? = { null },
        managedPackages: () -> List<String> = { emptyList() },
    ): RouteTable = RouteTable(
        buildList {
            addAll(mdmControlRoutes)
            // The OEM app-list query is never answered on the device.
            add(Route(MDM_HOST, QUERY_APPLICATION_PATH, RouteAction.Reject))
            add(hidingAppsRoute(managedPackages))
            add(xktptapiHidingAppsRoute(XktptapiHidingApps.MDM_PATH, managedPackages))
            add(xktptapiHidingAppsRoute(XktptapiHidingApps.SMDM_PATH, managedPackages))
            add(statusRoute())
            addAll(mockRoutes(mocks, mockBody))
            add(Route("dcp.changyan.com", "/dcp-upload/upload", RouteAction.Mock(200, JSON, BIGDATA_OK)))
        },
    )

    /**
     * Adds the APK download route next to [routes]. The MDM app downloads
     * `<prefix><md5>.apk` from [host]; the file comes from [files].
     */
    fun withApk(
        host: String,
        prefix: String,
        files: ApkFiles,
        mocks: () -> MockToggles = { MockToggles() },
        mockBody: (String) -> String? = { null },
        managedPackages: () -> List<String> = { emptyList() },
    ): RouteTable {
        if (host.isBlank() || !prefix.startsWith('/') || !prefix.endsWith('/')) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid APK route: $host$prefix")
        }
        return RouteTable(routes(mocks, mockBody, managedPackages).routes + apkRoute(host, prefix, files))
    }

    private val mdmControlRoutes = listOf(
        Route(MDM_HOST, "/mdm/sendMessageV3", RouteAction.Mock(200, JSON, MDM_OK)),
        Route(MDM_HOST, "/mdm/checkCodeV3", RouteAction.Mock(200, JSON, MDM_OK)),
        Route(MDM_HOST, "/mdm/dev/insertViolationRecord", RouteAction.Mock(200, JSON, MDM_OK)),
        Route(MDM_HOST, "/mdm/uploadViolationV4", RouteAction.Mock(200, JSON, MDM_OK)),
    )

    private fun hidingAppsRoute(managedPackages: () -> List<String>) = Route(
        MDM_HOST,
        HidingApps.PATH,
        RouteAction.Rewrite("getHidingApps") { request, origin ->
            HidingApps.rewrite(request, origin, managedPackages())
        },
    )

    private fun xktptapiHidingAppsRoute(path: String, managedPackages: () -> List<String>) = Route(
        XKTPTAPI_HOST,
        path,
        RouteAction.Rewrite("xktptapiHidingApps") { request, origin ->
            XktptapiHidingApps.rewrite(request, origin, managedPackages())
        },
    )

    private fun statusRoute() = Route(
        MDM_HOST,
        STATUS_PATH,
        RouteAction.Handler("networkStatus") { request ->
            if (request.method == "GET") {
                textResponse(200, DEVICE_STATUS, JSON_COMPACT)
            } else {
                textResponse(405, "Method Not Allowed")
            }
        },
    )

    private fun mockRoutes(
        mocks: () -> MockToggles,
        mockBody: (String) -> String?,
    ): List<Route> = MOCK_ENDPOINTS.map { endpoint ->
        Route(
            MDM_HOST,
            endpoint.path,
            RouteAction.Handler("mock:${endpoint.asset}") { _ ->
                val body = if (endpoint.enabled(mocks())) mockBody(endpoint.asset) else null
                body?.let { textResponse(200, it, JSON_COMPACT) }
            },
        )
    }

    private fun apkRoute(host: String, prefix: String, files: ApkFiles): Route {
        val path = "$prefix*"
        return Route(host, path, RouteAction.Handler("apk") { request ->
            val target = request.target.substringBefore('?')
            val md5 = target.removePrefix(prefix).removeSuffix(".apk")
            if (!target.startsWith(prefix) || !target.endsWith(".apk") || !MD5.matches(md5)) {
                MitmResponse(404, emptyList(), ByteArray(0))
            } else {
                val file = files.find(md5)
                if (file == null || !file.isFile) {
                    MitmResponse(404, emptyList(), ByteArray(0))
                } else {
                    MitmResponse.stream(
                        200,
                        listOf(
                            "Content-Type" to APK_TYPE,
                            "Content-Disposition" to "attachment; filename=\"$md5.apk\"",
                        ),
                        file.length(),
                    ) { output -> file.inputStream().use { it.copyTo(output) } }
                }
            }
        })
    }

    private val MD5 = Regex("[0-9a-f]{32}")
    private const val APK_TYPE = "application/vnd.android.package-archive"
}

/** Locates a locally cached APK by the MD5 in its download URL. */
fun interface ApkFiles {
    fun find(md5: String): File?
}
