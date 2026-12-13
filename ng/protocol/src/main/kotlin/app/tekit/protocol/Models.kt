package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The strict wire DTOs. They are decoded with [WireJson], so every field is required unless the
 * contract marks it optional; there are no compatibility defaults.
 */

@Serializable
data class HelloResult(
    val protocolVersion: Int,
    val daemonVersionCode: Int,
    val pid: Int,
    val uid: Int,
    val state: DaemonState,
)

@Serializable
enum class DaemonState {
    STARTING,
    SERVING,
    EXCLUSIVE,
    STOPPING,
}

@Serializable
data class DaemonStatus(
    val protocolVersion: Int,
    val pid: Int,
    val uid: Int,
    val state: DaemonState,
    val daemonVersionCode: Int,
    val appUid: Int,
    val appConnected: Boolean,
    val selfRegistered: Boolean,
    val cgroupDetached: Boolean,
    val lastError: String?,
)

@Serializable
data class DevicePolicy(
    val usbDebugging: Boolean,
    val allowDocumentsUi: Boolean,
    val allowBluetooth: Boolean,
    val vpnEnabled: Boolean,
    val alwaysRunApps: List<String>,
)

/** The item of the one-shot VPN restore that failed. */
@Serializable
enum class VpnRestoreStep {
    ALWAYS_ON,
    APP_OPS,
    CONFIRM_DIALOG,
}

@Serializable
data class VpnRestoreFailure(val step: VpnRestoreStep, val error: RpcError)

@Serializable
data class PermissionSnapshot(
    val accessibility: Boolean,
    val vpnAppOp: Boolean,
    val alwaysOnVpn: Boolean,
    val lockdown: Boolean,
    /** The daemon's current policy value, not a re-read of the system setting. */
    val vpnEnabled: Boolean,
    /** Failures of the one-shot restore for the current disabled transition; empty while enabled. */
    val vpnRestoreFailures: List<VpnRestoreFailure>,
)

@Serializable
data class StartActivityParams(val component: String)

@Serializable
data class DisplayBaselineParams(val measure: Boolean)

@Serializable
data class DisplayBaseline(val density: Int)

@Serializable
data class DisplayDensityParams(val density: Int)

@Serializable
data class DisplayTrial(val previousDensity: Int)

@Serializable
data class IflyLoginState(
    val userId: String = "",
    val schoolId: String = "",
    val classId: String = "",
) {
    val loggedIn: Boolean get() = userId.isNotEmpty() && userId != "0"
}

/** One `APP_INFO` row. [rating] is a Float and [appId] a Long because the provider stores them so. */
@Serializable
data class MdmRow(
    val appId: Long,
    val name: String,
    val iconUrl: String? = null,
    val packageName: String,
    val downloadUrl: String,
    val type: Int,
    val size: Long,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val rating: Float,
)

/** The row to write and how long the install may take; the APK files travel as AIDL descriptors. */
@Serializable
data class MdmInstallParams(
    val row: MdmRow,
    val timeoutMs: Long,
)

@Serializable
data class PackageParams(val packageName: String)

@Serializable
data class MdmReconcileParams(
    val scope: List<String>,
    val managed: List<String>,
)

@Serializable
data class MdmReconcileResult(
    val deleted: Int,
    val rows: Int,
    val missing: List<String>,
)

/** One `dataList` element of the OEM application list. [source] is written to `APP_INFO.TYPE`. */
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
    val source: Int,
)

/**
 * The App's normalised application list, sent gzip-compressed through the `callWithFile` descriptor.
 * Only rows whose package is in [scope] may be deleted; [keepPackages] are never deleted even when
 * they are absent from [dataList].
 */
@Serializable
data class AppListPayload(
    val dataList: List<AppListEntry>,
    val keepPackages: List<String>,
    val scope: List<String>,
)

@Serializable
enum class AppListChange {
    INSERT,
    UPDATE,
    DELETE,
}

/** The `APP_INFO` columns whose change makes an application-list update. */
@Serializable
enum class AppListField {
    NAME,
    VERSION_CODE,
}

@Serializable
data class AppListFieldChange(val field: AppListField, val current: String, val incoming: String)

@Serializable
data class AppListVersion(val name: String, val code: Int)

/**
 * One change of the pending sync. [name] is the incoming name, or the current one for a deletion;
 * [current] is null for an insertion and [incoming] is null for a deletion.
 */
@Serializable
data class AppListPlanEntry(
    val packageName: String,
    val change: AppListChange,
    val name: String,
    val current: AppListVersion?,
    val incoming: AppListVersion?,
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

@Serializable
data class AppListSyncResult(
    val synced: Int,
    val inserted: Int,
    val updated: Int,
    val deleted: Int,
    val rows: Int,
)

/** The self update to install; the APK travels as the AIDL file descriptor. */
@Serializable
data class UpdateInstallParams(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val timeoutMs: Long,
)

@Serializable
enum class UpdatePhase {
    IDLE,
    INSTALLING,
    INSTALLED,
    COMPLETE,
    FAILED,
}

@Serializable
data class UpdateStatus(
    val phase: UpdatePhase,
    val targetVersionCode: Int,
    val detail: String? = null,
)

@Serializable
enum class TeardownStep {
    @SerialName("uninstall_apps") UNINSTALL_APPS,
    @SerialName("mdm_rows") MDM_ROWS,
    @SerialName("mdm_policy") MDM_POLICY,
    @SerialName("system") SYSTEM,
    @SerialName("uninstall_self") UNINSTALL_SELF,
}

@Serializable
data class TeardownParams(
    val steps: List<TeardownStep>,
    val managedApps: List<String>,
    val mdmPackages: List<String>,
)

@Serializable
data class TeardownFailure(val step: TeardownStep, val error: RpcError)

@Serializable
data class TeardownResult(val failures: List<TeardownFailure>)

@Serializable data class TaskParams(val taskId: Int)

/** One entry of the system recents list. */
@Serializable
data class RecentTask(
    val taskId: Int,
    /** Package of the task's root activity. */
    val packageName: String,
    /** Flattened component of the root and of the top activity; null when the system omits it. */
    val baseActivity: String?,
    val topActivity: String?,
    /** `TaskDescription` label the app set for the task, if any. */
    val label: String?,
    /** Wall-clock time (ms) the task was last active. */
    val lastActiveAt: Long,
    /** The task still has a live process; false for tasks restored from disk. */
    val running: Boolean,
)

@Serializable data class RecentTasks(val tasks: List<RecentTask>)

@Serializable
data class ForegroundSwitchesParams(
    /** Wall-clock start (ms, inclusive) of the window; the window ends now. */
    val since: Long,
    /** Flattened components whose resumes are skipped as if they never happened. */
    val ignoredActivities: List<String>,
)

/** An activity resume of a package other than the one resumed before it. */
@Serializable data class ForegroundSwitch(val packageName: String, val at: Long)

@Serializable
data class ForegroundSwitches(
    /** Wall-clock end (ms, exclusive) of the window; the next query starts here. */
    val until: Long,
    /** Oldest first; at most [MAX_SWITCHES], the newest of the window. */
    val switches: List<ForegroundSwitch>,
) {
    companion object {
        /** Keeps the reply far below the binder transaction limit. */
        const val MAX_SWITCHES = 2000
    }
}
