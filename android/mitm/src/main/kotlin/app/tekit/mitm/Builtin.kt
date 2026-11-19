package app.tekit.mitm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File

/**
 * Routes for the OEM MDM cloud API. They are shared by the bootstrap boot network and by the VPN
 * MITM, so both phases answer the same way. Matching is host + path glob, first match wins; any
 * request that does not match is forwarded to the origin.
 */
object BuiltinMitm {
    private const val JSON = "application/json; charset=utf-8"
    private const val MDM_OK = """{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}"""
    private const val BIGDATA_OK = """{"code":200,"message":"","data":""}"""

    val routes = RouteTable(
        listOf(
            Route("api.changyan.com", "/mdm/sendMessageV3", RouteAction.Mock(200, JSON, MDM_OK)),
            Route("api.changyan.com", "/mdm/checkCodeV3", RouteAction.Mock(200, JSON, MDM_OK)),
            Route("api.changyan.com", "/mdm/dev/insertViolationRecord", RouteAction.Mock(200, JSON, MDM_OK)),
            Route("api.changyan.com", "/mdm/uploadViolationV4", RouteAction.Mock(200, JSON, MDM_OK)),
            Route("api.changyan.com", "/mdm/dev/queryApplicationByConditionV7", RouteAction.Reject),
            Route("dcp.changyan.com", "/dcp-upload/upload", RouteAction.Mock(200, JSON, BIGDATA_OK)),
        ),
    )

    /**
     * Adds the APK download route next to [routes]. The MDM app downloads
     * `<prefix><md5>.apk` from [host]; the file comes from [files].
     */
    fun withApk(host: String, prefix: String, files: ApkFiles): RouteTable {
        if (host.isBlank() || !prefix.startsWith('/') || !prefix.endsWith('/')) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid APK route: $host$prefix")
        }
        return RouteTable(routes.routes + apkRoute(host, prefix, files))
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
