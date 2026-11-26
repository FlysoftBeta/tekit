package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Product-level wire types shared by the App, the daemons, the boot installer and the boot
 * network. All of them are strict: every field required, unknown fields rejected by [WireJson].
 */

@Serializable
data class DeviceInfo(
    val serial: String,
    val model: String,
    val manufacturer: String,
    val sdkInt: Int,
)

/** An application record of the OEM MDM databases. */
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

/**
 * One `APP_INFO` row the way tekit reads and writes it. Only the columns tekit manages are
 * carried; the remaining NOT NULL columns are written with the same fixed values the OEM client
 * uses for unknown fields.
 */
@Serializable
data class MdmAppRow(
    /** SQLite `_id`; 0 means "not read from a database" (fresh row). */
    val id: Long = 0,
    val appId: Int = 0,
    val name: String = "",
    val iconUrl: String = "",
    val packageName: String = "",
    val downloadUrl: String = "",
    val androidSignature: String = "",
    val md5: String = "",
    val size: Long = 0,
    val versionCode: Int = 0,
    val versionName: String = "",
    val rating: Double = 0.0,
    val showHiding: Int = 0,
    val source: Int = 0,
) {
    fun toMdmApp(): MdmApp = MdmApp(
        appId = appId,
        name = name.ifBlank { packageName },
        packageName = packageName,
        downloadUrl = downloadUrl,
        versionCode = versionCode,
        versionName = versionName,
        size = size,
        rating = rating.toInt(),
        signature = androidSignature,
        md5 = md5,
    )
}

@Serializable
data class MdmWriteResult(val storeRowId: Long, val serviceRowId: Long)

@Serializable
data class MdmDeleteResult(val storeDeleted: Int, val serviceDeleted: Int)

@Serializable
data class MdmPackages(val packages: List<String>)

// ---------------------------------------------------------------------------------------------
// Application list refresh.

/** One `list` / `dataList` element of `queryApplicationByConditionV7`, normalised by the App. */
@Serializable
data class AppListEntry(
    val appId: Int = 0,
    val name: String = "",
    val iconUrl: String = "",
    val packageName: String = "",
    val downloadUrl: String = "",
    val signature: String = "",
    val md5: String = "",
    val size: Long = 0,
    val versionCode: Int = 0,
    val versionName: String = "",
    val rating: Double = 0.0,
    val showHiding: Int = 0,
    val source: Int = 0,
) {
    fun toRow(): MdmAppRow = MdmAppRow(
        appId = appId,
        name = name,
        iconUrl = iconUrl,
        packageName = packageName,
        downloadUrl = downloadUrl,
        androidSignature = signature,
        md5 = md5,
        size = size,
        versionCode = versionCode,
        versionName = versionName,
        rating = rating,
        showHiding = showHiding,
        source = source,
    )
}

/**
 * Written by the App next to the network module's fetch result; teksystemd reads it through the
 * shell helper and applies it to both MDM databases.
 */
@Serializable
data class AppListPayload(val dataList: List<AppListEntry>)

/** Path of an App-private JSON file produced by the refresh button. */
@Serializable
data class AppListSyncParams(val path: String)

@Serializable
data class AppListSyncResult(
    val synced: Int,
    val inserted: Int,
    val deleted: Int,
    val storeRows: Int,
    val serviceRows: Int,
)

// ---------------------------------------------------------------------------------------------
// Configuration.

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

/** Per-endpoint toggles for the network module's fixed mocks. */
@Serializable
data class MockToggles(
    val teaManage: Boolean = true,
    val userStrategy: Boolean = true,
    val devStrategy: Boolean = true,
    val wobSite: Boolean = true,
    val appSite: Boolean = true,
)

/** App-side configuration; missing fields use these defaults. */
@Serializable
data class AppConfig(
    val catalogs: List<String> = emptyList(),
    val download: DownloadConfig = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
    val mitm: MitmConfig = MitmConfig(emptyList()),
    val mocks: MockToggles = MockToggles(),
)

/** A catalog manifest served by a host catalog. */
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
    val label: String? = null,
)

@Serializable
data class Catalog(val apps: List<CatalogApp>, val name: String? = null)

// ---------------------------------------------------------------------------------------------
// Bootstrap.

/** Pushed by the boot installer to [Endpoints.BOOTSTRAP_CONFIG_PATH]. */
@Serializable
data class BootstrapConfig(
    val version: Int,
    /** The MDM record tekit installs for itself in both OEM databases. */
    val selfApp: MdmApp,
    val appConfig: AppConfig = AppConfig(),
) {
    companion object {
        const val VERSION = 3
    }
}

@Serializable
enum class BootstrapPhase {
    @SerialName("starting") STARTING,
    @SerialName("network_checked") NETWORK_CHECKED,
    @SerialName("mdm_written") MDM_WRITTEN,
    @SerialName("installing") INSTALLING,
    @SerialName("app_installed") APP_INSTALLED,
    @SerialName("complete") COMPLETE,
    @SerialName("failed") FAILED,
}

/** Written by teksystemd to [Endpoints.STATE_PATH]; polled by the boot installer. */
@Serializable
data class BootstrapStatus(
    val phase: BootstrapPhase,
    val detail: String?,
    val updatedAt: Long,
)

/** The network module's answer to the bootstrap reachability check. */
@Serializable
data class NetworkStatus(
    /** Always "tekit"; the boot installer and the App both require it. */
    val network: String,
    /** "boot" for the host boot network, "device" for the App's own network module. */
    val role: String,
    val version: Int,
)

// ---------------------------------------------------------------------------------------------
// Runtime status and permissions.

@Serializable
data class HelperStatus(val role: Role, val pid: Int, val uid: Int)

@Serializable
data class RootdStatus(
    val pid: Int,
    val uid: Int,
    val helpers: List<HelperStatus>,
)

@Serializable
data class SystemdStatus(
    /** UID the daemon actually runs as; 1000 on the target device. */
    val uid: Int,
    val pid: Int,
    val protocolVersion: Int,
    val rootd: RootdStatus?,
    val update: UpdateStatus,
)

/**
 * Everything the permission page and the daemon's guard own. Every field must be true before the
 * App opens its main UI.
 */
@Serializable
data class PermissionSnapshot(
    val accessibility: Boolean,
    /** AppOps `ACTIVATE_VPN` for the App's package. */
    val activateVpn: Boolean,
    val alwaysOnVpn: Boolean,
    val lockdown: Boolean,
) {
    val satisfied: Boolean get() = accessibility && activateVpn && alwaysOnVpn && lockdown
}

// ---------------------------------------------------------------------------------------------
// Self update.

@Serializable
enum class UpdatePhase {
    @SerialName("idle") IDLE,
    @SerialName("preparing") PREPARING,
    @SerialName("switching") SWITCHING,
    @SerialName("restarting") RESTARTING,
    @SerialName("installing_app") INSTALLING_APP,
    @SerialName("complete") COMPLETE,
    @SerialName("failed") FAILED,
    @SerialName("rolled_back") ROLLED_BACK,
}

@Serializable
data class UpdateStatus(
    val phase: UpdatePhase,
    val detail: String?,
    val versionCode: Int,
    val versionName: String,
    val updatedAt: Long,
)

/** The App selected an update package; the daemon opens a staging session. */
@Serializable
data class UpdateBeginParams(val versionCode: Int, val versionName: String)

/**
 * One chunk of one file of the extracted update package. [name] is a path below the package's
 * `current/` directory (`tekit.apk`, `tekrootd`, `teksystemd`, `version.json`).
 */
@Serializable
data class UpdateFileChunk(
    val name: String,
    val offset: Long,
    val totalSize: Long,
    val base64: String,
)

@Serializable
data class UpdateFileResult(val received: Long)

/** `current/version.json` inside a release directory. */
@Serializable
data class ReleaseManifest(
    val versionCode: Int,
    val versionName: String,
    val apkMd5: String,
    /** Hex MD5 of the signing certificate DER, same value as [MdmApp.signature]. */
    val signature: String,
) {
    companion object {
        const val VERSION = 1
    }
}
