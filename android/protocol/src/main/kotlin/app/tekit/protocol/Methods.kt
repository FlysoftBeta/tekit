package app.tekit.protocol

import kotlinx.serialization.KSerializer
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

    val SystemdReboot = Method("systemd.reboot", Unit.serializer(), Unit.serializer())

    /**
     * Ensures the device's USB-debugging state matches the App's toggle: asserts (or removes) tekit's
     * helper device policy in the OEM mdmservice so the MDM allows USB and adb, then sets
     * `adb_enabled`. Called at startup and on change; idempotent.
     */
    val SystemdSetUsbDebugging =
        Method("systemd.setUsbDebugging", SetUsbDebuggingParams.serializer(), Unit.serializer())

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

    /** Begins the App's application-list upload; the payload is gzip-compressed JSON. */
    val SystemdAppListBegin = Method("systemd.appListBegin", AppListUploadBegin.serializer(), Unit.serializer())
    val SystemdAppListChunk = Method("systemd.appListChunk", AppListUploadChunk.serializer(), Unit.serializer())
    /** Finishes the upload and returns the changes it would make; nothing is written yet. */
    val SystemdAppListPlan = Method("systemd.appListPlan", Unit.serializer(), AppListPlan.serializer())

    /**
     * Applies the selected entries of the planned list, recomputed against the databases as they
     * are now, and refreshes the OEM policy. The plan is consumed whatever the outcome.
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

    val SystemdUpdateBegin =
        Method("systemd.updateBegin", UpdateBeginParams.serializer(), UpdateStatus.serializer())
    val SystemdUpdateWrite =
        Method("systemd.updateWrite", UpdateFileChunk.serializer(), UpdateFileResult.serializer())
    val SystemdUpdateCommit = Method("systemd.updateCommit", Unit.serializer(), UpdateStatus.serializer())
    val SystemdUpdateStatus = Method("systemd.updateStatus", Unit.serializer(), UpdateStatus.serializer())
}

@Serializable data class PackageParams(val packageName: String)

/** The App's USB-debugging toggle; the daemon converges the MDM policy and `adb_enabled` to it. */
@Serializable data class SetUsbDebuggingParams(val enabled: Boolean)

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
    /** `TaskDescription` primary color (ARGB), 0 when the app set none. */
    val color: Int,
    /** Wall-clock time (ms) the task was last active. */
    val lastActiveAt: Long,
    /** The task still has a live process; false for tasks restored from disk. */
    val running: Boolean,
)

@Serializable data class RecentTasks(val tasks: List<RecentTask>)

/**
 * One tekit install: the MDM row to write to both databases and the locally readable APK to
 * publish and install. teksystemd waits for PackageManager to report [MdmApp.packageName] at
 * [MdmApp.versionCode] or higher.
 */
@Serializable
data class MdmInstallParams(
    val app: MdmApp,
    val path: String,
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
