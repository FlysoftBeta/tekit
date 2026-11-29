package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Product-level types shared by the App, the daemons, the boot installer and the boot network.
 * [WireJson] rejects unknown fields; a default only exists where a field is documented as optional
 * (configuration seeds and catalog manifests).
 */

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
 * carried; the remaining NOT NULL columns keep the fixed values the OEM client uses. It travels
 * only over the binary helper wire, never as JSON.
 */
data class MdmAppRow(
    val appId: Long = 0,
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
    companion object {
        fun fromMdmApp(app: MdmApp, showHiding: Int = 0): MdmAppRow = MdmAppRow(
            appId = app.appId.toLong(),
            name = app.name,
            packageName = app.packageName,
            downloadUrl = app.downloadUrl,
            androidSignature = app.signature,
            md5 = app.md5,
            size = app.size,
            versionCode = app.versionCode,
            versionName = app.versionName,
            rating = app.rating.toDouble(),
            showHiding = showHiding,
        )

        /**
         * The fields the incremental sync compares. Rows with equal values are left untouched so
         * the OEM database keeps its `_id` and the row count stays stable.
         */
        fun sameValues(left: MdmAppRow, right: MdmAppRow): Boolean = changes(left, right).isEmpty()

        /** The compared fields whose values differ, with both values rendered as text. */
        fun changes(current: MdmAppRow, incoming: MdmAppRow): List<AppListFieldChange> = buildList {
            fun check(field: AppListField, left: Any, right: Any) {
                if (left != right) add(AppListFieldChange(field, left.toString(), right.toString()))
            }
            check(AppListField.APP_ID, current.appId, incoming.appId)
            check(AppListField.NAME, current.name, incoming.name)
            check(AppListField.ICON, current.iconUrl, incoming.iconUrl)
            check(AppListField.PACKAGE_NAME, current.packageName, incoming.packageName)
            check(AppListField.DOWNLOAD_URL, current.downloadUrl, incoming.downloadUrl)
            check(AppListField.SIGNATURE, current.androidSignature, incoming.androidSignature)
            check(AppListField.MD5, current.md5, incoming.md5)
            check(AppListField.SIZE, current.size, incoming.size)
            check(AppListField.VERSION_CODE, current.versionCode, incoming.versionCode)
            check(AppListField.VERSION_NAME, current.versionName, incoming.versionName)
            check(AppListField.RATING, current.rating, incoming.rating)
            check(AppListField.SHOW_HIDING, current.showHiding, incoming.showHiding)
            check(AppListField.SOURCE, current.source, incoming.source)
        }
    }
}

/** The `APP_INFO` columns tekit compares, named after the columns. */
@Serializable
enum class AppListField {
    APP_ID,
    NAME,
    ICON,
    PACKAGE_NAME,
    DOWNLOAD_URL,
    SIGNATURE,
    MD5,
    SIZE,
    VERSION_CODE,
    VERSION_NAME,
    RATING,
    SHOW_HIDING,
    SOURCE,
}

@Serializable
data class AppListFieldChange(val field: AppListField, val current: String, val incoming: String)

// ---------------------------------------------------------------------------------------------
// Application list refresh.

/** One `list` / `dataList` element of `queryApplicationByConditionV7`, normalised by the App. */
@Serializable
data class AppListEntry(
    val appId: Long,
    val name: String,
    val iconUrl: String,
    val packageName: String,
    val downloadUrl: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val versionCode: Int,
    val versionName: String,
    val rating: Double,
    val showHiding: Int,
    val source: Int,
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
 * The App's normalised application list, uploaded gzip-compressed in chunks. The sync never
 * deletes the MDM rows of [keepPackages], the App's `managedApps` (rows written by tekit installs).
 */
@Serializable
data class AppListPayload(val dataList: List<AppListEntry>, val keepPackages: List<String>)

@Serializable
enum class AppListChange { INSERT, UPDATE, DELETE }

@Serializable
enum class AppListDatabase { STORE, SERVICE }

@Serializable
data class AppListVersion(val name: String, val code: Int)

/**
 * One change of the pending sync, merged over both databases. [name] is the incoming name, or the
 * current one for a deletion; [current] is null for an insertion and [incoming] for a deletion.
 * [fields] lists what an update changes, merged over the databases it applies to.
 */
@Serializable
data class AppListPlanEntry(
    val packageName: String,
    val change: AppListChange,
    val name: String,
    val current: AppListVersion?,
    val incoming: AppListVersion?,
    val databases: List<AppListDatabase>,
    val fields: List<AppListFieldChange>,
)

/** The changes the uploaded list would make; [synced] is the number of uploaded rows. */
@Serializable
data class AppListPlan(val synced: Int, val entries: List<AppListPlanEntry>)

@Serializable
data class AppListChangeKey(val packageName: String, val change: AppListChange)

/** The plan entries to apply; tekit's own row is always re-asserted. */
@Serializable
data class AppListApply(val selected: List<AppListChangeKey>)

/** Bounds of the chunked App-to-teksystemd uploads (application list and self update). */
object UploadLimits {
    /** Raw bytes per chunk; base64 keeps one Binder transaction well below its 1 MiB buffer. */
    const val MAX_CHUNK_BYTES = 256 * 1024

    /** Largest single file of an update package; the APK carries the native libraries. */
    const val MAX_UPDATE_FILE_BYTES = 512L * 1024 * 1024
}

@Serializable
data class AppListUploadBegin(val compressedSize: Int)

@Serializable
data class AppListUploadChunk(val index: Int, val base64: String)

@Serializable
data class AppListSyncResult(
    val synced: Int,
    val inserted: Int,
    val updated: Int,
    val deleted: Int,
    val storeRows: Int,
    val serviceRows: Int,
)

// ---------------------------------------------------------------------------------------------
// OEM login state and the launcher's per-user application table.

/**
 * The iFlytek login identity read on demand from the OEM login provider by teksystemd. Empty fields
 * mean "not logged in": the App cannot build an MDM request without them.
 */
@Serializable
data class IflyLoginState(
    val userId: String = "",
    val schoolId: String = "",
    val classId: String = "",
) {
    val loggedIn: Boolean get() = userId.isNotEmpty() && userId != "0"
}

/** One row of the OEM launcher's `mdm_appInfo` table; `hidingFlag` is always 1 for tekit's rows. */
@Serializable
data class LauncherAppRow(val packageName: String, val appName: String)

/**
 * Ensures every row exists for [userId]. Existing rows are updated in place so their `id` and the
 * table's autoincrement sequence stay stable.
 */
@Serializable
data class LauncherEnsureParams(val userId: String, val apps: List<LauncherAppRow>)

@Serializable
data class LauncherEnsureResult(val inserted: Int, val updated: Int)

/** Deletes the package from every user's rows; the user identity is deliberately not involved. */
@Serializable
data class LauncherRemoveParams(val packageName: String)

@Serializable
data class LauncherRemoveResult(val deleted: Int)

// ---------------------------------------------------------------------------------------------
// Configuration (owned by the App at runtime; the deploy record only seeds it).


/** Per-endpoint toggles for the network module's fixed mocks. */
@Serializable
data class MockToggles(
    val teaManage: Boolean = true,
    val userStrategy: Boolean = true,
    val devStrategy: Boolean = true,
    val wobSite: Boolean = true,
    val appSite: Boolean = true,
)

/**
 * App-side configuration; missing fields use these defaults. The MITM certificate and the MDM
 * download location are compiled into the App and daemon build, not carried here.
 */
@Serializable
data class AppConfig(
    /** Catalog server roots ending in `/`; the App appends `api/v1/manifest`. */
    val catalogs: List<String> = emptyList(),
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
// Deployment record: `state/deploy.json`.

/** The installer-provided deployment input; consumed once, then the App owns the configuration. */
@Serializable
data class DeployInput(val appConfig: AppConfig = AppConfig())

@Serializable
enum class DeployPhase {
    /** The installer wrote the record; tekadbd has not started yet. */
    @SerialName("starting") STARTING,
    /** tekadbd is driving the engineering-mode UI and launching tekboot. */
    @SerialName("launching") LAUNCHING,
    @SerialName("network_checked") NETWORK_CHECKED,
    @SerialName("mdm_written") MDM_WRITTEN,
    @SerialName("installing") INSTALLING,
    @SerialName("app_installed") APP_INSTALLED,
    @SerialName("complete") COMPLETE,
    @SerialName("failed") FAILED,
}

@Serializable
data class DeployStatus(
    val phase: DeployPhase,
    val detail: String?,
    val updatedAt: Long,
)

/**
 * The single deployment record. `deploy` is the installer input and is removed once the App has
 * adopted the configuration and confirmed the handover; `status` is the deployment progress.
 */
@Serializable
data class DeployRecord(
    val version: Int = VERSION,
    val deploy: DeployInput? = null,
    val status: DeployStatus,
) {
    companion object {
        const val VERSION = 1

        /** `state/deploy.json`; versioned by the rules in `docs/upgrade.md`. */
        val FORMAT = RecordFormat("deploy.json", VERSION, serializer())
    }
}

/** The network module's answer to the bootstrap reachability check. */
@Serializable
data class NetworkStatus(
    /** Always "tekit"; the boot installer and the App both require it. */
    val network: String,
    /** "boot" for the host boot network, "device" for the App's own network module. */
    val role: String,
    val version: Int,
)

/**
 * One frame of the boot network's `WS /passthrough`: the request is relayed to the origin as is,
 * [headers] are `[name, value]` pairs.
 */
@Serializable
data class PassthroughRequest(
    val id: Int,
    val method: String,
    val url: String,
    val headers: List<List<String>>,
    val bodyBase64: String?,
)

/** The origin's answer to one [PassthroughRequest]; a relay failure is status 502. */
@Serializable
data class PassthroughResponse(
    val id: Int,
    val status: Int,
    val headers: List<List<String>>,
    val bodyBase64: String,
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
    /** The App install failed; `current` and `previous` are being exchanged back. */
    @SerialName("rolling_back") ROLLING_BACK,
    /** The failed release sits in `previous/`; [UpdateStatus.versionCode] names it. */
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

/**
 * `state/update.json`, the hand-over between the release that starts a self update and the one it
 * switches to (and back, on rollback). Part of the frozen upgrade contract (`docs/upgrade.md`):
 * the version stays 1 and [UpdateStatus]/[UpdatePhase] never change shape.
 */
@Serializable
data class UpdateRecord(
    val version: Int = VERSION,
    val status: UpdateStatus,
) {
    companion object {
        const val VERSION = 1

        val FORMAT = RecordFormat("update.json", VERSION, serializer())
    }
}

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
)
