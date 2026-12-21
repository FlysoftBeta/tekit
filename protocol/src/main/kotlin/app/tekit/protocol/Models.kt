package app.tekit.protocol

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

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
    val daemonVersion: String,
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
    val pid: Int,
    val uid: Int,
    val state: DaemonState,
    val daemonVersion: String,
    val appUid: Int,
    val appConnected: Boolean,
    val cgroupDetached: Boolean,
    val lastError: String?,
)

@Serializable
data class DevicePolicy(
    val usbDebugging: Boolean,
    val allowDocumentsUi: Boolean,
    val allowBluetooth: Boolean,
    val alwaysRunApps: List<String>,
    /** Whether the user selected Companion as the Home long-press handler. */
    val dockAssistant: Boolean = false,
)

@Serializable
data class PermissionSnapshot(val accessibility: Boolean)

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
    /** Android longVersionCode, or null when the package is absent. */
    val installedVersionCode: Long? = null,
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

/** The full Android version PackageManager reports after an install. */
@Serializable
data class MdmInstalled(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
)

/**
 * The APK set for one install into the daemon's Managed Profile. [files] describes the
 * descriptors in order: base first, then the splits. Primary owns the install allowlist entry and
 * the local verification after the reply.
 */
@Serializable
data class ProfileInstallParams(
    val packageName: String,
    val versionCode: Long,
    val files: List<InstallFile>,
    val timeoutMs: Long,
)

/** The full Android version the Managed Profile package service reports after an install. */
@Serializable
data class ProfileInstalled(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
)

@Serializable
data class PackageParams(val packageName: String)

@Serializable
data class PackageVersionsParams(val packageNames: List<String>) {
    companion object {
        const val MAX_PACKAGES = 128
    }
}

@Serializable
data class InstalledPackageVersion(val versionCode: Long, val versionName: String)

/** Each requested Main User package has one entry. A null value confirms absence. */
@Serializable
data class PackageVersions(val versions: Map<String, InstalledPackageVersion?>)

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

/** Identifies the installed Primary APK after Daemon verifies the package and its contents. */
@Serializable
data class UpdateInstallReceipt(
    val versionCode: Int,
    val md5: String,
)

/** One failed item of `companion.remove`; the message names the main-user operation that failed. */
@Serializable
data class CompanionRemoveFailure(val error: RpcError)

/** Empty failures mean cleanup succeeded and Main User package absence was confirmed. */
@Serializable
data class CompanionRemoveResult(val failures: List<CompanionRemoveFailure>)

/** One failed item of `companion.setup`; the message names the main-user operation that failed. */
@Serializable
data class CompanionSetupFailure(val error: RpcError)

/**
 * An empty failure list means setup completed. A positive Main User package readback can
 * confirm installation even if setup fails. An unconfirmed installation leaves the record intact.
 */
@Serializable
data class CompanionSetupResult(
    val failures: List<CompanionSetupFailure>,
    @Required val installationConfirmed: Boolean = failures.isEmpty(),
) {
    init {
        if (!installationConfirmed && failures.isEmpty()) {
            throw SerializationException("Completed setup requires a confirmed installation")
        }
    }
}

/** One failed item of `managedProfile.delete`; the message names the profile operation that failed. */
@Serializable
data class ManagedProfileDeleteFailure(val error: RpcError)

/** Empty failures mean the target's absence and Main User settings cleanup were confirmed. */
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
