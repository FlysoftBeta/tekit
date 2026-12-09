package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Product-level types shared by the App, the daemons, the boot installer and the boot network.
 * [WireJson] rejects unknown fields; a default only exists where a field is documented as optional
 * (configuration seeds).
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
    /** `APP_INFO.APP_TYPE`; [APP_TYPE_TEKIT] on every row tekit owns, 0 on an OEM list row. */
    val appType: Int = 0,
) {
    companion object {
        /** `APP_TYPE` of a tekit-owned row: tekit's own app and every app tekit installs. */
        const val APP_TYPE_TEKIT = 2

        /**
         * The base row for a third-party app tekit installs. `SHOW_HIDING` and the borrowed display
         * identity are not set here: every tekit-owned row (self and installed apps alike) is finished
         * by the same owned-row derivation, so this carries only the app's intrinsic metadata.
         */
        fun fromMdmApp(app: MdmApp): MdmAppRow = MdmAppRow(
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
        )

        /**
         * What the application-list sync treats as a change of an existing package: its name or
         * versionCode. Other columns drift between the server and the OEM-written rows without
         * meaning anything, so they never make an update on their own; an update still writes
         * the whole row.
         */
        fun listChanges(current: MdmAppRow, incoming: MdmAppRow): List<AppListFieldChange> = buildList {
            if (current.name != incoming.name) {
                add(AppListFieldChange(AppListField.NAME, current.name, incoming.name))
            }
            if (current.versionCode != incoming.versionCode) {
                val change = AppListFieldChange(
                    AppListField.VERSION_CODE,
                    current.versionCode.toString(),
                    incoming.versionCode.toString(),
                )
                add(change)
            }
        }
    }
}

/** The `APP_INFO` columns whose change makes an application-list update. */
@Serializable
enum class AppListField {
    NAME,
    VERSION_CODE,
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
 * The App's normalised application list, passed to teksystemd gzip-compressed as a file descriptor. The sync never
 * deletes the MDM rows of [keepPackages]: the App's `managedApps` plus its `mdmScope`, so an install
 * that has written its row but is not managed yet keeps it.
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

/** Bounds of the chunked App-to-teksystemd upload of a self update. */
object UploadLimits {
    /**
     * Raw bytes per chunk. It travels as a base64 UTF-16 string in a oneway callAsync, whose
     * transactions share half of the 1 MiB Binder buffer: 64 KiB becomes about 175 KiB.
     */
    const val MAX_CHUNK_BYTES = 64 * 1024

    /** Largest single file of an update package; the APK carries the native libraries. */
    const val MAX_UPDATE_FILE_BYTES = 512L * 1024 * 1024
}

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
// OEM login state.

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

// ---------------------------------------------------------------------------------------------
// Configuration (owned by the App at runtime; the deploy record only carries the installer's seed).

/**
 * What the MITM does to one OEM interface while its toggle is on; with the toggle off the request
 * reaches the origin unchanged.
 */
enum class MockKind {
    /** Answers with a fixed body. */
    MOCK,

    /** Answers 403 and records nothing. */
    REJECT,

    /** Adds tekit's apps to the origin's hidden-app answer. */
    HIDE_APPS,
}

/**
 * Every OEM interface the MITM intercepts, each switched by one [MockToggles] field. The network
 * module's own status API is not here: it is never switched off.
 */
enum class MockEndpoint(val host: String, val path: String, val kind: MockKind) {
    SEND_MESSAGE(Endpoints.NETWORK_HOST, "/mdm/sendMessageV3", MockKind.MOCK),
    CHECK_CODE(Endpoints.NETWORK_HOST, "/mdm/checkCodeV3", MockKind.MOCK),
    INSERT_VIOLATION_RECORD(Endpoints.NETWORK_HOST, "/mdm/dev/insertViolationRecord", MockKind.MOCK),
    UPLOAD_VIOLATION(Endpoints.NETWORK_HOST, "/mdm/uploadViolationV4", MockKind.MOCK),
    QUERY_APPLICATION(Endpoints.NETWORK_HOST, Endpoints.MDM_APP_LIST_PATH, MockKind.REJECT),
    HIDING_APPS(Endpoints.NETWORK_HOST, "/mdm/getHidingApps", MockKind.HIDE_APPS),
    XKTPTAPI_HIDING_APPS(Endpoints.XKTPTAPI_HOST, "/mdm/getHidingApps", MockKind.HIDE_APPS),
    XKTPTAPI_SMDM_HIDING_APPS(Endpoints.XKTPTAPI_HOST, "/smdm/getHidingApps", MockKind.HIDE_APPS),
    TEA_MANAGE(Endpoints.NETWORK_HOST, "/mdm/teaManage/getTeaManageData", MockKind.MOCK),
    USER_STRATEGY(Endpoints.NETWORK_HOST, "/mdm/getUserStrategyListV4", MockKind.MOCK),
    DEV_STRATEGY(Endpoints.NETWORK_HOST, "/mdm/getDevStrategyListV4", MockKind.MOCK),
    WOB_SITE(Endpoints.NETWORK_HOST, "/mdm/site/getLatestWOBSiteListV6", MockKind.MOCK),
    APP_SITE(Endpoints.NETWORK_HOST, "/mdm/site/getAppSiteV1", MockKind.MOCK),
    DCP_UPLOAD(Endpoints.DCP_HOST, "/dcp-upload/upload", MockKind.MOCK),
    ;

    fun enabled(toggles: MockToggles): Boolean = when (this) {
        SEND_MESSAGE -> toggles.sendMessage
        CHECK_CODE -> toggles.checkCode
        INSERT_VIOLATION_RECORD -> toggles.insertViolationRecord
        UPLOAD_VIOLATION -> toggles.uploadViolation
        QUERY_APPLICATION -> toggles.queryApplication
        HIDING_APPS -> toggles.hidingApps
        XKTPTAPI_HIDING_APPS -> toggles.xktptapiHidingApps
        XKTPTAPI_SMDM_HIDING_APPS -> toggles.xktptapiSmdmHidingApps
        TEA_MANAGE -> toggles.teaManage
        USER_STRATEGY -> toggles.userStrategy
        DEV_STRATEGY -> toggles.devStrategy
        WOB_SITE -> toggles.wobSite
        APP_SITE -> toggles.appSite
        DCP_UPLOAD -> toggles.dcpUpload
    }

    fun toggle(toggles: MockToggles, enabled: Boolean): MockToggles = when (this) {
        SEND_MESSAGE -> toggles.copy(sendMessage = enabled)
        CHECK_CODE -> toggles.copy(checkCode = enabled)
        INSERT_VIOLATION_RECORD -> toggles.copy(insertViolationRecord = enabled)
        UPLOAD_VIOLATION -> toggles.copy(uploadViolation = enabled)
        QUERY_APPLICATION -> toggles.copy(queryApplication = enabled)
        HIDING_APPS -> toggles.copy(hidingApps = enabled)
        XKTPTAPI_HIDING_APPS -> toggles.copy(xktptapiHidingApps = enabled)
        XKTPTAPI_SMDM_HIDING_APPS -> toggles.copy(xktptapiSmdmHidingApps = enabled)
        TEA_MANAGE -> toggles.copy(teaManage = enabled)
        USER_STRATEGY -> toggles.copy(userStrategy = enabled)
        DEV_STRATEGY -> toggles.copy(devStrategy = enabled)
        WOB_SITE -> toggles.copy(wobSite = enabled)
        APP_SITE -> toggles.copy(appSite = enabled)
        DCP_UPLOAD -> toggles.copy(dcpUpload = enabled)
    }
}

/** One switch per [MockEndpoint]; everything is intercepted by default. */
@Serializable
data class MockToggles(
    val sendMessage: Boolean = true,
    val checkCode: Boolean = true,
    val insertViolationRecord: Boolean = true,
    val uploadViolation: Boolean = true,
    val queryApplication: Boolean = true,
    val hidingApps: Boolean = true,
    val xktptapiHidingApps: Boolean = true,
    val xktptapiSmdmHidingApps: Boolean = true,
    val teaManage: Boolean = true,
    val userStrategy: Boolean = true,
    val devStrategy: Boolean = true,
    val wobSite: Boolean = true,
    val appSite: Boolean = true,
    val dcpUpload: Boolean = true,
)

/**
 * App-side configuration; missing fields use these defaults. The MITM certificate and the MDM
 * download location are compiled into the App and daemon build, not carried here.
 */
@Serializable
data class AppConfig(
    val mocks: MockToggles = MockToggles(),
    /** USB debugging (adb) toggle; the App is the source of truth and ensures it via teksystemd. */
    val usbDebugging: Boolean = false,
    /** Lets the App drive the engineering mode on its own while the daemon is not connected. */
    val autoActivation: Boolean = true,
    /**
     * Lets mihomo name the app behind each connection for PROCESS-NAME rules. Off by default: the
     * lookup costs a uid query per matched connection, and without it the kernel runs with
     * `find-process-mode: off`.
     */
    val findProcess: Boolean = false,
)

// ---------------------------------------------------------------------------------------------
// Deployment record: `state/deploy.json`.

/**
 * The installer-provided deployment input; consumed once, then the App owns the configuration.
 * [appConfig] is the App configuration seed exactly as the installer read it: only the App decodes
 * it, every process in between passes it on unread. [release] is the release the installer pushed;
 * the deployment exchanges it into `current/` when it was pushed to `incoming/`. Null only in a
 * record upgraded from version 3, which did not name it.
 */
@Serializable
data class DeployInput(val appConfig: JsonObject = JsonObject(emptyMap()), val release: ReleaseManifest?)

@Serializable
enum class DeployPhase {
    /** The installer wrote the record; tekadbd has not started yet. */
    @SerialName("starting") STARTING,
    /** tekadbd is driving the engineering-mode UI and launching tekboot. */
    @SerialName("launching") LAUNCHING,
    /** tekboot took the deployment over from tekadbd and is bringing tekrootd up. */
    @SerialName("booting") BOOTING,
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
 * The single deployment record. `deployId` names one installer run: every writer changes the
 * record only while it still carries the id it works for, so a run that was replaced never writes
 * over its successor. `deploy` is the installer input and is removed once the App has adopted the
 * configuration and confirmed the handover; `status` is the deployment progress.
 */
@Serializable
data class DeployRecord(
    val version: Int = VERSION,
    val deployId: String,
    val deploy: DeployInput? = null,
    val status: DeployStatus,
) {
    companion object {
        const val VERSION = 4

        /** The id of a record upgraded from version 3, which had none; every reader derives the same one. */
        const val UPGRADED_DEPLOY_ID = "upgraded-from-v3"

        /** `state/deploy.json`; versioned by the rules in `docs/upgrade.md`. */
        val FORMAT = RecordFormat(
            name = "deploy.json",
            current = VERSION,
            serializer = serializer(),
            upgrades = mapOf(1 to ::dropCatalogs, 2 to ::addBootingPhase, 3 to ::addDeployId),
        )

        /**
         * Version 3 adds the [DeployPhase.BOOTING] phase. A version 2 record holds none of it, so
         * only the version changes; an older release reading a version 3 record restores its backup.
         */
        private fun addBootingPhase(old: JsonObject): JsonObject =
            JsonObject(old + ("version" to JsonPrimitive(3)))

        /**
         * Version 4 names each installer run ([UPGRADED_DEPLOY_ID] for the run a version 3 record
         * belongs to) and lets the input carry the release it expects in `current/`. A version 3
         * input was pushed straight into `current/`, so its release is null.
         */
        private fun addDeployId(old: JsonObject): JsonObject {
            val deploy = old["deploy"] as? JsonObject
            val upgraded = if (deploy == null) old else old + ("deploy" to JsonObject(deploy + ("release" to JsonNull)))
            return JsonObject(upgraded + mapOf("version" to JsonPrimitive(4), "deployId" to JsonPrimitive(UPGRADED_DEPLOY_ID)))
        }

        /** Version 1 seeded `deploy.appConfig.catalogs`; [AppConfig] has no catalogs since version 2. */
        private fun dropCatalogs(old: JsonObject): JsonObject {
            val deploy = old["deploy"] as? JsonObject
            val appConfig = deploy?.get("appConfig") as? JsonObject
            val upgraded = if (deploy == null || appConfig == null) {
                old
            } else {
                old + ("deploy" to JsonObject(deploy + ("appConfig" to JsonObject(appConfig - "catalogs"))))
            }
            return JsonObject(upgraded + ("version" to JsonPrimitive(2)))
        }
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
    /** Null while the daemon has not loaded `state/update.json` (waiting for the user to unlock). */
    val update: UpdateStatus?,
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
