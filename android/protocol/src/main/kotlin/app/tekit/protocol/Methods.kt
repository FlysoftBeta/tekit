package app.tekit.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer

class Method<P, R>(
    val name: String,
    val params: KSerializer<P>,
    val result: KSerializer<R>,
)

// The daemons share this frame protocol only for the teksystemd<->tekrootd link.

@Serializable
data class PingResult(
    val role: Role,
    val pid: Int,
    val uid: Int,
    val uptimeMs: Long,
    /** Process name (`PR_SET_NAME`) the peer set; verifies the expected binary is running. */
    val processName: String,
)

/** App-facing methods handled by teksystemd. */
object Methods {
    val Ping = Method("ping", Unit.serializer(), PingResult.serializer())

    /** One snapshot used by the App's status surfaces. */
    val SystemdStatus = Method("systemd.status", Unit.serializer(), app.tekit.protocol.SystemdStatus.serializer())

    /** Deployment input for the App to adopt once; [ErrorCode.NOT_FOUND] after completion. */
    val SystemdDeployConfig = Method("systemd.deployConfig", Unit.serializer(), DeployInput.serializer())
    /** Deployment progress; also how the App notices a pending handover. */
    val SystemdDeployStatus = Method("systemd.deployStatus", Unit.serializer(), DeployStatus.serializer())
    /** The App confirms it adopted the deployment input and finished the handover. */
    val SystemdDeployComplete = Method("systemd.deployComplete", Unit.serializer(), Unit.serializer())

    /**
     * The App cannot adopt the deployment input (its configuration seed does not decode): the
     * deployment fails with [DeployFailParams.detail], which the installer reports.
     */
    val SystemdDeployFail = Method("systemd.deployFail", DeployFailParams.serializer(), Unit.serializer())

    val SystemdReboot = Method("systemd.reboot", Unit.serializer(), Unit.serializer())

    /** Starts the activity of a flattened `package/class` component as the user, like `am start -W -n`. */
    val SystemdStartActivity = Method("systemd.startActivity", StartActivityParams.serializer(), Unit.serializer())

    /**
     * Stops tekrootd and then teksystemd once the reply is sent. [ErrorCode.BAD_REQUEST] while a
     * self-update is in progress.
     */
    val SystemdStop = Method("systemd.stop", Unit.serializer(), Unit.serializer())

    /**
     * Ensures the device's USB-debugging state matches the App's toggle: asserts (or removes) tekit's
     * helper device policy in the OEM mdmservice so the MDM allows USB and adb, then sets
     * `adb_enabled`. Called at startup and on change; idempotent.
     */
    val SystemdSetPolicy = Method("systemd.setPolicy", DevicePolicy.serializer(), Unit.serializer())

    /** Deletes one package's row from both databases (the single-package part of applydelta). */
    val SystemdMdmRemove = Method("systemd.mdmRemove", PackageParams.serializer(), Unit.serializer())

    /**
     * Brings both databases into line with the App's ownership at startup: every row whose package
     * is in `scope` but not in `managed` (and is not tekit's own) is deleted, tekit's own row is
     * re-asserted, and rows outside `scope` are left untouched. The App then collapses its scope to
     * `managed`.
     */
    val SystemdMdmReconcile =
        Method("systemd.mdmReconcile", MdmReconcileParams.serializer(), MdmReconcileResult.serializer())

    /** Deletes a package through PackageManager, then refreshes the OEM whitelist. */
    val SystemdUninstall = Method("systemd.uninstall", PackageParams.serializer(), Unit.serializer())

    /**
     * Writes the package's row to both databases (applydelta), copies the APK to public storage,
     * refreshes the OEM whitelist, broadcasts the silent-install request and waits for
     * PackageManager to report the version. The App records the package in its scope before the
     * call, so a crash leaves the row for the next reconcile to clean up.
     */
    val SystemdMdmInstall =
        Method("systemd.mdmInstall", MdmInstallParams.serializer(), Unit.serializer())

    /**
     * Bridge-only: carried by `ISystemdService.appListPlan`, which passes the App's gzip list as a
     * file descriptor, so [Handlers] never registers it. Returns the changes the list would make;
     * nothing is written.
     */
    val SystemdAppListPlan = Method("systemd.appListPlan", Unit.serializer(), AppListPlan.serializer())

    /**
     * Bridge-only: carried by `ISystemdService.appListApply` with the same gzip list as a file
     * descriptor. Applies the selected entries, planned against the databases as they are now, and
     * refreshes the OEM policy.
     */
    val SystemdAppListApply = Method("systemd.appListApply", AppListApply.serializer(), AppListSyncResult.serializer())

    /**
     * Reads the OEM login state now; teksystemd keeps no copy, so every pull is a fresh provider
     * read. Cancelled or unreadable data is returned as an all-empty [IflyLoginState].
     */
    val SystemdIflyLogin = Method("systemd.iflyLogin", Unit.serializer(), IflyLoginState.serializer())

    val SystemdPermissions =
        Method("systemd.permissions", Unit.serializer(), PermissionSnapshot.serializer())
    /** Re-applies everything the guard can set; returns the resulting snapshot. */
    val SystemdRepairPermissions =
        Method("systemd.repairPermissions", Unit.serializer(), PermissionSnapshot.serializer())

    /** The system's recent tasks of user 0, most recent first; raw, the App decides what to show. */
    val SystemdRecentTasks = Method("systemd.recentTasks", Unit.serializer(), RecentTasks.serializer())
    /** Brings a recent task to the front the way the system recents screen does. */
    val SystemdTaskStart = Method("systemd.taskStart", TaskParams.serializer(), Unit.serializer())
    /** Removes a recent task (and finishes its activities), like swiping its card away; idempotent. */
    val SystemdTaskRemove = Method("systemd.taskRemove", TaskParams.serializer(), Unit.serializer())
    /**
     * The task's snapshot as the system persisted it when the task last left the screen, scaled
     * down to a JPEG; NOT_FOUND when the system has none.
     */
    /** Foreground switches of user 0 from UsageStats; raw, the App decides what counts as a use. */
    val SystemdForegroundSwitches =
        Method("systemd.foregroundSwitches", ForegroundSwitchesParams.serializer(), ForegroundSwitches.serializer())

    /**
     * The display density the device falls back to after `wm density reset`, measured before the
     * last App install by this daemon process; NOT_FOUND when it has none and may not measure now.
     */
    val SystemdDisplayBaseline =
        Method("systemd.displayBaseline", DisplayBaselineParams.serializer(), DisplayBaseline.serializer())
    /** Applies a density that teksystemd undoes after [DisplayTrial.TIMEOUT_MS] unless confirmed. */
    val SystemdDisplayTry = Method("systemd.displayTry", DisplayDensityParams.serializer(), Unit.serializer())
    /** Keeps the density on trial; NOT_FOUND when it was already undone. */
    val SystemdDisplayConfirm = Method("systemd.displayConfirm", Unit.serializer(), Unit.serializer())
    /** Undoes the density on trial now; idempotent. */
    val SystemdDisplayCancel = Method("systemd.displayCancel", Unit.serializer(), Unit.serializer())

    /**
     * Removes what tekit changed on the device, running the requested [TeardownStep]s in their
     * declared order. A failed step does not stop the following ones, except that
     * [TeardownStep.DAEMON_DATA] and [TeardownStep.UNINSTALL_SELF] run only when nothing failed.
     * Both run after the reply is sent, and teksystemd exits after them.
     */
    val SystemdTeardown = Method("systemd.teardown", TeardownParams.serializer(), TeardownResult.serializer())

    val SystemdUpdateBegin =
        Method("systemd.updateBegin", UpdateBeginParams.serializer(), UpdateStatus.serializer())

    /**
     * Bridge-only: carried by `ISystemdService.updateWrite`, which passes the file's bytes as a file
     * descriptor, so [Handlers] never registers it. Writes one whole file into the staging session.
     */
    val SystemdUpdateWrite = Method("systemd.updateWrite", UpdateFileParams.serializer(), Unit.serializer())

    /** The collected log items, newest first. */
    val SystemdLogList = Method("systemd.logList", Unit.serializer(), LogItemList.serializer())

    /**
     * Bridge-only: carried by `ISystemdService.logOpen`, which returns the item's file as a file
     * descriptor, so [Handlers] never registers it. NOT_FOUND when the item or file is missing.
     */
    val SystemdLogOpen = Method("systemd.logOpen", LogOpenParams.serializer(), Unit.serializer())

    /** Deletes one item; NOT_FOUND when it does not exist. */
    val SystemdLogDelete = Method("systemd.logDelete", LogIdParams.serializer(), Unit.serializer())

    /** Deletes every item, the one whose window is open included. */
    val SystemdLogClear = Method("systemd.logClear", Unit.serializer(), Unit.serializer())

    /** Saves an item now with the reason [LogTriggerReason.MANUAL]; UNAVAILABLE while capture is not running. */
    val SystemdLogTriggerNow = Method("systemd.logTriggerNow", Unit.serializer(), Unit.serializer())

    val SystemdUpdateCommit = Method("systemd.updateCommit", Unit.serializer(), UpdateStatus.serializer())
    val SystemdUpdateStatus = Method("systemd.updateStatus", Unit.serializer(), UpdateStatus.serializer())
}

@Serializable data class PackageParams(val packageName: String)

@Serializable data class DeployFailParams(val detail: String)

@Serializable data class StartActivityParams(val component: String)

/** One part of removing tekit from the device; declared in the order teksystemd runs them. */
@Serializable
enum class TeardownStep {
    /** Uninstalls every app tekit installed. */
    @SerialName("uninstall_apps") UNINSTALL_APPS,

    /** Deletes tekit's rows (its own and every app it owns) from both MDM databases and un-hides them. */
    @SerialName("mdm_databases") MDM_DATABASES,

    /** Removes the USB-debugging helper policy and tekit's `install_whitelist` entries. */
    @SerialName("mdm_policy") MDM_POLICY,

    /**
     * Stops the ensure engine and restores the system settings it kept: the assistant, the
     * status-bar VPN icon, always-on VPN and lockdown, the accessibility service, the display
     * density override, `adb_enabled`, DocumentsUI back to its default state, `show_navigationbar`
     * cleared, the Bluetooth user restrictions applied again and tekit removed from
     * `persistent_app_white_list`.
     */
    @SerialName("system") SYSTEM,

    /** Deletes `/data/local/tmp/tekit` and stops tekrootd. */
    @SerialName("daemon_data") DAEMON_DATA,

    /** Uninstalls `app.tekit` itself. */
    @SerialName("uninstall_self") UNINSTALL_SELF,
}

@Serializable
data class TeardownParams(
    val steps: List<TeardownStep>,
    /** Packages tekit installed; [TeardownStep.UNINSTALL_APPS] removes them. */
    val managedApps: List<String>,
    /** Packages tekit may own an MDM row for, without `app.tekit`; [TeardownStep.MDM_DATABASES] deletes them. */
    val mdmPackages: List<String>,
)

@Serializable data class TeardownFailure(val step: TeardownStep, val error: RpcError)

@Serializable
data class TeardownResult(
    /** Empty when every step ran; the deferred steps then follow the reply. */
    val failures: List<TeardownFailure>,
)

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
data class DisplayBaselineParams(
    /** Measure now when this daemon process has no measurement. */
    val measure: Boolean,
)

@Serializable data class DisplayBaseline(val density: Int)

@Serializable data class DisplayDensityParams(val density: Int)

object DisplayTrial {
    const val TIMEOUT_MS = 10_000L
}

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
 * One tekit install: the MDM row to write to both databases and the locally readable APK to
 * publish and install. teksystemd waits for PackageManager to report [MdmApp.packageName] at
 * [MdmApp.versionCode] or higher.
 */
@Serializable
data class MdmInstallParams(
    val app: MdmApp,
    /** The base APK first, then the selected splits; all are written into one install session. */
    val paths: List<String>,
)

/** The App's view, at startup, of what tekit owns in the two OEM databases. */
@Serializable
data class MdmReconcileParams(
    /** Every package tekit may own a row for in either database; a superset of [managed]. */
    val scope: List<String>,
    /** Packages tekit still manages; their rows are kept, the rest of [scope] is deleted. */
    val managed: List<String>,
)

@Serializable
data class MdmReconcileResult(
    val deleted: Int,
    val storeRows: Int,
    val serviceRows: Int,
    /**
     * Managed packages missing a row in at least one database. teksystemd has no authoritative row
     * data for third-party apps, so it reports them instead of recreating them.
     */
    val missing: List<String>,
)
