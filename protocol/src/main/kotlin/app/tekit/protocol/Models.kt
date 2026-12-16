package app.tekit.protocol

import kotlinx.serialization.Serializable

/**
 * The strict wire DTOs. They are decoded with [WireJson], so every field is required unless the
 * contract marks it optional; there are no compatibility defaults.
 */

/**
 * One request relayed to the boot host's private passthrough. The boot host forwards it to the
 * origin and returns [BootPassthroughResponse]; the frame is only used when the boot network is
 * present and the origin route would otherwise be answered by the rewriter.
 */
@Serializable
data class BootPassthroughRequest(
    val method: String,
    val url: String,
    val headers: List<List<String>>,
    val bodyBase64: String? = null,
)

@Serializable
data class BootPassthroughResponse(
    val status: Int,
    val headers: List<List<String>>,
    val bodyBase64: String,
)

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

/** The result of the one-shot `vpn.restore` op; the App stops the VPN only when it is empty. */
@Serializable
data class VpnRestoreResult(val failures: List<VpnRestoreFailure>)

@Serializable
data class PermissionSnapshot(
    val accessibility: Boolean,
    val vpnAppOp: Boolean,
    val alwaysOnVpn: Boolean,
    val lockdown: Boolean,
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

/** [grantType] is the device's product line, matched against an app-list element's `proIds`. */
@Serializable
data class IflyLoginState(
    val userId: String = "",
    val schoolId: String = "",
    val classId: String = "",
    val grantType: String = "",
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

/** One row of the mdmservice application catalogue together with the installed package, if any. */
@Serializable
data class MdmApp(
    val row: MdmRow,
    /** null means the catalogue has the row but the package is not installed. */
    val installedVersionCode: Int? = null,
    val installedVersionName: String? = null,
)

/** The catalogue as the system-app store sees it; [truncated] is set when the list hit the cap. */
@Serializable
data class MdmApps(
    val apps: List<MdmApp>,
    val truncated: Boolean = false,
)

/**
 * One APK of an install as the App inspected it. The daemon writes the descriptor into the session
 * and commits only when the bytes it read have the lowercase hex [md5] and, unless [size] is 0
 * (unknown), exactly [size] bytes.
 */
@Serializable
data class InstallFile(
    val size: Long,
    val md5: String,
)

/**
 * The target package of one install. The `APP_INFO` row is written separately with
 * [Methods.MdmRowWrite], so an install never writes or deletes catalogue rows. [files] describes
 * the descriptors in order: base first, then the splits.
 */
@Serializable
data class MdmInstallParams(
    val packageName: String,
    val versionCode: Int,
    val files: List<InstallFile>,
    val timeoutMs: Long,
)

/** The version PackageManager reports after an install; the App may rewrite the row to match. */
@Serializable
data class MdmInstalled(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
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
 * Every catalogue row absent from [dataList] is a deletion candidate, except the packages in
 * [keepPackages] and tekit itself; the plan is reviewed by the user before anything is written.
 */
@Serializable
data class AppListPayload(
    val dataList: List<AppListEntry>,
    val keepPackages: List<String>,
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

/**
 * The self update to install; the APK travels as the AIDL file descriptor, and [md5] and [size]
 * describe exactly the bytes the daemon must read from it.
 */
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

/** One failed item of `companion.remove`; the message names the main-user operation that failed. */
@Serializable
data class CompanionRemoveFailure(val error: RpcError)

/** The result of `companion.remove`; an empty failure list means the main side is removed. */
@Serializable
data class CompanionRemoveResult(val failures: List<CompanionRemoveFailure>)

/** One failed item of `managedProfile.delete`; the message names the profile operation that failed. */
@Serializable
data class ManagedProfileDeleteFailure(val error: RpcError)

/** The result of `managedProfile.delete`; an empty failure list means the profile is gone. */
@Serializable
data class ManagedProfileDeleteResult(val failures: List<ManagedProfileDeleteFailure>)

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

/**
 * The managed profile of the daemon's parent user as the system reports it. `profileUserId` and the
 * installed-package fields are null when the corresponding fact does not exist; `ownerKnown` is
 * false when the profile owner could not be queried, which is never reported as "no owner".
 * [conflict] is the name of the rule that blocks adopting or creating the profile, or null.
 */
@Serializable
data class ProfileStatus(
    val parentUserId: Int,
    val profileUserId: Int?,
    val managed: Boolean,
    val ownerKnown: Boolean,
    val owner: String?,
    val enabled: Boolean,
    val quietMode: Boolean,
    val initialized: Boolean,
    val running: Boolean,
    val unlocked: Boolean,
    val packageInstalled: Boolean,
    val installedVersionCode: Int?,
    val installedVersionName: String?,
    val sourceDir: String?,
    val canCreate: Boolean,
    val conflict: String?,
)

/** One managed-profile ensure request; [name] is the label the system creates the profile with. */
@Serializable
data class ProfileEnsureParams(
    val name: String,
    val timeoutMs: Long,
)

/** [created] is true only when this call created the profile; an adopted profile reports false. */
@Serializable
data class ProfileEnsureResult(
    val created: Boolean,
    val status: ProfileStatus,
)

@Serializable
data class ProfileInstallSelfParams(
    val profileUserId: Int,
    val timeoutMs: Long,
)

/** The installed base APK facts of one package in the target user. */
@Serializable
data class InstalledPackage(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val sourceDir: String,
)

/** The result of `IDaemonService.takeCompanionTun`: [token] identifies the TUN the descriptor came from. */
@Serializable
data class CompanionTunTake(val token: String)
