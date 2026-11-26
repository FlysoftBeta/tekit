package app.tekit.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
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

    /** One snapshot used by the App's status surfaces and by the permission guard. */
    val SystemdStatus = Method("systemd.status", Unit.serializer(), app.tekit.protocol.SystemdStatus.serializer())

    /** Configuration pushed by the boot installer; [ErrorCode.NOT_FOUND] without bootstrap. */
    val SystemdBootstrapConfig =
        Method("systemd.bootstrapConfig", Unit.serializer(), BootstrapConfig.serializer())
    val SystemdBootstrapStatus =
        Method("systemd.bootstrapStatus", Unit.serializer(), BootstrapStatus.serializer())
    /** The App confirms its daemon link and VPN, finishing the installer's bootstrap. */
    val SystemdBootstrapComplete =
        Method("systemd.bootstrapComplete", Unit.serializer(), Unit.serializer())

    val SystemdDeviceInfo = Method("systemd.deviceInfo", Unit.serializer(), DeviceInfo.serializer())
    val SystemdReboot = Method("systemd.reboot", Unit.serializer(), Unit.serializer())

    val SystemdMdmUpsert = Method("systemd.mdmUpsert", MdmApp.serializer(), MdmWriteResult.serializer())
    val SystemdMdmRemove = Method("systemd.mdmRemove", PackageParams.serializer(), MdmDeleteResult.serializer())
    val SystemdMdmPackages = Method("systemd.mdmPackages", Unit.serializer(), MdmPackages.serializer())
    /** The rows of `mdmservice.APP_INFO`; the App lists managed apps without catalogs. */
    val SystemdMdmApps =
        Method("systemd.mdmApps", Unit.serializer(), ListSerializer(MdmAppRow.serializer()))

    /** Applies an App-produced [AppListPayload] to both MDM databases and refreshes policy. */
    val SystemdAppListSync =
        Method("systemd.appListSync", AppListSyncParams.serializer(), AppListSyncResult.serializer())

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
