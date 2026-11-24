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

/** One row for mdmservice.REMOTE_APP_INFO; the service downloads/installs it without UI. */
@Serializable
data class MdmRemoteApp(
    val appId: Int,
    val name: String,
    val packageName: String,
    val iconUrl: String,
    val downloadUrl: String,
    val size: Long,
    val versionCode: Int,
    val versionName: String,
    val rating: Int,
    val appType: Int,
    val forceInstall: Int,
    val forceInstallRank: Int,
    val type: Int,
)

@Serializable
data class MdmRemoteResult(val rowId: Long, val serviceStarted: Boolean)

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
    val iconUrl: String? = null,
    val apkUrl: String? = null,
    val source: String? = null,
)

@Serializable
data class Catalog(val apps: List<CatalogApp>, val name: String? = null)

/** App-side configuration; missing fields use these defaults. */
@Serializable
data class AppConfig(
    val catalogs: List<String> = emptyList(),
    val download: DownloadConfig = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
    val mitm: MitmConfig = MitmConfig(emptyList()),
)

/** Legacy bootstrap shape retained only for migration; new code uses [AppConfig]. */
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

/** Server response for `GET /api/v1/devices/{serial}/bootstrap`. */
@Serializable
data class BootstrapPayload(
    val config: DeviceConfig,
    val selfApp: MdmApp,
)

/** Pushed by the boot installer to [Endpoints.BOOTSTRAP_CONFIG_PATH]. */
@Serializable
data class BootstrapConfig(
    val version: Int,
    val config: DeviceConfig,
    val selfApp: MdmApp,
    val appConfig: AppConfig = AppConfig(),
) {
    companion object {
        const val VERSION = 2
    }
}

@Serializable
enum class BootstrapPhase {
    @SerialName("starting") STARTING,
    @SerialName("mdm_written") MDM_WRITTEN,
    @SerialName("app_installed") APP_INSTALLED,
    @SerialName("complete") COMPLETE,
    @SerialName("failed") FAILED,
}

/** Written by eng to [Endpoints.BOOTSTRAP_STATUS_PATH]; polled by the boot installer. */
@Serializable
data class BootstrapStatus(
    val phase: BootstrapPhase,
    val detail: String?,
    val updatedAt: Long,
    val installer: InstallerState = InstallerState(),
    val whitelistedThisBoot: Boolean = false,
)

@Serializable
data class InstallerState(val rebootedAt: Long? = null)
