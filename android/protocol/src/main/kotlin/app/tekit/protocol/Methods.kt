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

    val SystemdMdmUpsert = Method("systemd.mdmUpsert", MdmApp.serializer(), Unit.serializer())
    val SystemdMdmRemove = Method("systemd.mdmRemove", PackageParams.serializer(), Unit.serializer())

    /** Deletes a package through PackageManager, then refreshes the OEM whitelist. */
    val SystemdUninstall = Method("systemd.uninstall", PackageParams.serializer(), Unit.serializer())

    /**
     * Copies the APK to public storage, broadcasts the OEM silent-install request, waits for
     * PackageManager to report the version and refreshes the OEM whitelist.
     */
    val SystemdMdmInstall =
        Method("systemd.mdmInstall", MdmInstallParams.serializer(), Unit.serializer())

    /** Begins the App's application-list upload; the payload is gzip-compressed JSON. */
    val SystemdAppListBegin = Method("systemd.appListBegin", AppListUploadBegin.serializer(), Unit.serializer())
    val SystemdAppListChunk = Method("systemd.appListChunk", AppListUploadChunk.serializer(), Unit.serializer())
    /** Applies the uploaded list to both MDM databases and refreshes the OEM policy. */
    val SystemdAppListCommit = Method("systemd.appListCommit", Unit.serializer(), AppListSyncResult.serializer())

    val SystemdPermissions =
        Method("systemd.permissions", Unit.serializer(), PermissionSnapshot.serializer())
    /** Re-applies everything the guard can set; returns the resulting snapshot. */
    val SystemdRepairPermissions =
        Method("systemd.repairPermissions", Unit.serializer(), PermissionSnapshot.serializer())

    val SystemdUpdateBegin =
        Method("systemd.updateBegin", UpdateBeginParams.serializer(), UpdateStatus.serializer())
    val SystemdUpdateWrite =
        Method("systemd.updateWrite", UpdateFileChunk.serializer(), UpdateFileResult.serializer())
    val SystemdUpdateCommit = Method("systemd.updateCommit", Unit.serializer(), UpdateStatus.serializer())
    val SystemdUpdateStatus = Method("systemd.updateStatus", Unit.serializer(), UpdateStatus.serializer())
}

@Serializable data class PackageParams(val packageName: String)

/** A locally readable APK plus the package/version PackageManager should report afterwards. */
@Serializable
data class MdmInstallParams(
    val path: String,
    val packageName: String,
    val versionCode: Long,
)
