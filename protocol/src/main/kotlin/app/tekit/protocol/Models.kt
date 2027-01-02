package app.tekit.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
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
    val appUid: Int,
    val appConnected: Boolean,
    val selfRegistered: Boolean,
    val lastError: String?,
)

/**
 * The daemon's hydration state; independent of [DaemonState].
 *
 * `HYDRATED` is what the App declares in its attach reply. `APP_READY` means the App is visible
 * but has not confirmed hydration yet: it declares itself not hydrated, or the App cannot be
 * reached yet. `NOT_HYDRATED` means Main is hidden.
 */
@Serializable
enum class HydrationState {
    HYDRATED,
    APP_READY,
    NOT_HYDRATED,
}

/** The App's own role: one APK installed as Main or in its managed Companion profile. */
@Serializable
enum class AppRole {
    MAIN,
    COMPANION,
}

@Serializable
data class HydrationStatus(val state: HydrationState)

/** One failed item of a dehydrate or hydrate-apps transition. */
@Serializable
data class LifecycleFailure(val step: String, val error: RpcError)

/** The packages to hide during dehydrate; tekit itself is always handled separately. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class DehydrateParams(
    val apps: List<String>,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val fromActionKey: Boolean = false,
)

@Serializable
data class DehydrateResult(val failures: List<LifecycleFailure>)

/** The packages to unhide during hydration; tekit itself is already visible. */
@Serializable
data class HydrateAppsParams(val apps: List<String>)

@Serializable
data class HydrateAppsResult(val failures: List<LifecycleFailure>)

@Serializable
data class DevicePolicy(
    val usbDebugging: Boolean,
    val allowDocumentsUi: Boolean,
    val allowBluetooth: Boolean,
    /** VPN capability flag for the policy wire format. Tekit maintains the VPN gates while active. */
    val vpnEnabled: Boolean,
    val alwaysRunApps: List<String>,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class DevicePolicyUpdate(
    val policy: DevicePolicy,
    val autoStopOemComponents: Boolean,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val managedApps: List<String>? = null,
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
)

/** Whether Main is allowlisted for each SPRD rule. Null means the rule could not be read. */
@Serializable
data class SprdStartupStatus(
    val autoLaunch: Boolean?,
    val secondaryLaunch: Boolean?,
    val lockscreenCleanupExempt: Boolean?,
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
data class DisplayRecoveryPlan(val trialDensity: Int, val restoreDensity: Int? = null)

@Serializable
data class DisplayRecoveryResult(val density: Int, val restored: Boolean)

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
 * The target package of one install. The `APP_INFO` row is written separately with
 * [Methods.MdmRowWrite], so an install never writes or deletes catalogue rows.
 */
@Serializable
data class MdmInstallParams(
    val packageName: String,
    val versionCode: Int,
    val size: Long,
    val timeoutMs: Long,
)

/**
 * High-level owned-row writes. The App has already chosen the disguise package and cached its
 * display identity; the daemon stores the supplied rows and adds their packages to the install
 * whitelist.
 */
@Serializable
data class OwnedRowWriteParams(
    val rows: List<MdmRow>,
    val refresh: Boolean = false,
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
data class UpdateToken(val token: String) {
    companion object {
        const val MAX_APK_BYTES: Long = 512L * 1024 * 1024
    }
}

/** Verified identity of the APK in the daemon's install session. */
@Serializable
data class StagedUpdate(val versionCode: Int, val md5: String)

@Serializable
data class UpdateCommitParams(val token: String, val timeoutMs: Long)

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
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val fromActionKey: Boolean = false,
)

@Serializable
data class TeardownFailure(val step: TeardownStep, val error: RpcError)

@Serializable
data class TeardownResult(val failures: List<TeardownFailure>)

@Serializable data class TaskParams(val taskId: Int)

@Serializable enum class DockSplitSide { START, END }

@Serializable data class DockSplitApp(val packageName: String, val taskId: Int? = null)

@Serializable data class DockSplitStart(val app: DockSplitApp, val side: DockSplitSide)

@Serializable data class DockSplitPick(val app: DockSplitApp, val dockTaskId: Int)

@Serializable
data class FloatingBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

@Serializable
data class LiveFloatOpen(
    val taskId: Int?,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val packageName: String? = null,
)

@Serializable
enum class FloatingOrientation { PORTRAIT, LANDSCAPE }

@Serializable
data class FloatingLaunchLayout(val width: Int = 0, val height: Int = 0, val orientation: FloatingOrientation? = null)

/** Logical app coordinates and the physical dimensions of the surface receiving the projection. */
@Serializable
data class FloatingDisplayProjection(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val bufferWidth: Int,
    val bufferHeight: Int,
)

@Serializable
data class FloatingDisplayTask(
    val taskId: Int,
    val width: Int,
    val height: Int,
    val activity: String? = null,
    val resizable: Boolean? = null,
    val orientation: FloatingOrientation? = null,
    val projection: FloatingDisplayProjection? = null,
)

@Serializable data class DockPanePosition(val x: Int, val y: Int, val dockTaskId: Int)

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
