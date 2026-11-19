package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Product-level wire types shared by the App, the daemons, the server and the boot installer.
 * All of them are strict: every field required, unknown fields rejected by [WireJson].
 */

@Serializable
data class DeviceInfo(
    val serial: String,
    val model: String,
    val manufacturer: String,
    val sdkInt: Int,
)

/** An application record of the OEM MDM databases. Identical for both databases. */
@Serializable
data class MdmApp(
    val appId: Int,
    val name: String,
    val packageName: String,
    /** URL stored in `APP_INFO.DOWNLOAD_URL`; the MDM app downloads the APK from it. */
    val downloadUrl: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val rating: Int,
    /** Hex MD5 of the signing certificate DER. */
    val signature: String,
    /** Hex MD5 of the APK file. */
    val md5: String,
)

@Serializable
data class MdmWriteResult(val storeRowId: Long, val serviceRowId: Long)

@Serializable
data class MdmDeleteResult(val storeDeleted: Int, val serviceDeleted: Int)

/** Result of a write into the single database a cmdsrvpriv scoped to that package owns. */
@Serializable
data class MdmRowResult(val rowId: Long)

@Serializable
data class MdmDeleteCount(val deleted: Int)

@Serializable
data class MdmPackages(val packages: List<String>)

// Server API.

@Serializable
data class RegisterDeviceParams(
    val serial: String,
    val model: String,
    val manufacturer: String,
    val sdkInt: Int,
)

@Serializable
data class DeviceRegistration(val serial: String, val token: String, val serverUrl: String)

/** Where MDM downloads are served from: `<scheme>://<host><pathPrefix><md5>.apk`. */
@Serializable
data class DownloadConfig(val scheme: String, val host: String, val pathPrefix: String) {
    fun url(md5: String): String = "$scheme://$host$pathPrefix$md5.apk"
}

/** A TLS certificate (chain and PKCS#8 key in one PEM) plus the host pattern it is served for. */
@Serializable
data class MitmCert(val hostPattern: String, val pem: String)

@Serializable
data class MitmConfig(val certs: List<MitmCert>)

@Serializable
data class CatalogApp(
    val appId: Int,
    val name: String,
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val rating: Int,
    val signature: String,
    val md5: String,
)

@Serializable
data class Catalog(val apps: List<CatalogApp>)

/** Everything the App needs after bootstrap. Persisted by the App and owned by it afterwards. */
@Serializable
data class DeviceConfig(
    val serverUrl: String,
    val token: String,
    val selfPackage: String,
    val download: DownloadConfig,
    val mitm: MitmConfig,
    val vpnPackages: List<String>,
)

// Bootstrap.

@Serializable
data class BootNetworkSpec(
    /** Host the MDM download requests are addressed to; also intercepted for the control API. */
    val serverHost: String,
    val apkPathPrefix: String,
    /** Packages whose HTTP(S) traffic is redirected to the boot network. */
    val targets: List<String>,
    val certs: List<MitmCert>,
)

/** Server response for `GET /api/v1/devices/{serial}/bootstrap`. */
@Serializable
data class BootstrapPayload(
    val config: DeviceConfig,
    val selfApp: MdmApp,
    val bootNetwork: BootNetworkSpec,
)

@Serializable
data class BootNetworkConfig(val apkPath: String, val spec: BootNetworkSpec)

/** Pushed by the boot installer to [Endpoints.BOOTSTRAP_CONFIG_PATH]. */
@Serializable
data class BootstrapConfig(
    val version: Int,
    val config: DeviceConfig,
    val selfApp: MdmApp,
    val bootNetwork: BootNetworkConfig,
) {
    companion object {
        const val VERSION = 1
    }
}

@Serializable
enum class BootstrapPhase {
    @SerialName("starting") STARTING,
    @SerialName("network_ready") NETWORK_READY,
    @SerialName("mdm_written") MDM_WRITTEN,
    @SerialName("app_installed") APP_INSTALLED,
    @SerialName("complete") COMPLETE,
    @SerialName("failed") FAILED,
}

/** Written by eng to [Endpoints.BOOTSTRAP_STATUS_PATH]; polled by the boot installer. */
@Serializable
data class BootstrapStatus(val phase: BootstrapPhase, val detail: String?, val updatedAt: Long)
