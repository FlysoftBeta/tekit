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

class EventType<P>(val name: String, val payload: KSerializer<P>)

// Common to every daemon.

@Serializable
data class PingResult(
    val role: Role,
    val pid: Int,
    val uid: Int,
    val uptimeMs: Long,
    /** SELinux context; the installed policy is part of the fixed capability surface. */
    val context: String,
)

// adb

@Serializable data class ResolveUidParams(val packageName: String, val userId: Int)

@Serializable data class ResolveUidResult(val packageName: String, val uid: Int)

/** Always-on VPN of the device owner user. A null [packageName] turns always-on off. */
@Serializable
data class AlwaysOnVpn(
    val packageName: String?,
    val lockdown: Boolean,
    /** Packages allowed to bypass the VPN while lockdown is on. */
    val lockdownAllowlist: List<String>,
)

// eng, facing the App

@Serializable data class PrivInfo(val packageName: String, val uid: Int, val pid: Int)

@Serializable data class PackageParams(val packageName: String)

@Serializable data class Identity(val uid: Int, val gid: Int, val pid: Int, val context: String)

@Serializable data class WriteFileResult(val path: String, val bytes: Long)

@Serializable data class ReadFileResult(val path: String, val content: String)

@Serializable
data class PackageFileParams(val packageName: String, val path: String)

@Serializable
data class PackageWriteParams(val packageName: String, val path: String, val content: String)

@Serializable
data class PingReport(val nodeId: String, val result: PingResult?, val rttMs: Long?, val error: RpcError?)

/**
 * Fixed five-minute window during which the MDM applications may update installed system apps.
 * [expiresAt] is epoch milliseconds and is null whenever [active] is false.
 */
@Serializable
data class SystemUpdateWindowState(val active: Boolean, val expiresAt: Long?)

object Methods {
    val Ping = Method("ping", Unit.serializer(), PingResult.serializer())
    val Shutdown = Method("shutdown", Unit.serializer(), Unit.serializer())

    val AdbResolveUid =
        Method("adb.resolveUid", ResolveUidParams.serializer(), ResolveUidResult.serializer())

    val EngTopology = Method("eng.topology", Unit.serializer(), TopologySnapshot.serializer())
    val EngPingAll =
        Method("eng.pingAll", Unit.serializer(), ListSerializer(PingReport.serializer()))
    val EngResolveUid =
        Method("eng.resolveUid", PackageParams.serializer(), ResolveUidResult.serializer())
    val EngSetAlwaysOnVpn = Method("eng.setAlwaysOnVpn", AlwaysOnVpn.serializer(), Unit.serializer())
    val EngGetAlwaysOnVpn = Method("eng.getAlwaysOnVpn", Unit.serializer(), AlwaysOnVpn.serializer())
    val EngSetSystemUpdateWindow =
        Method("eng.setSystemUpdateWindow", Boolean.serializer(), SystemUpdateWindowState.serializer())
    val EngGetSystemUpdateWindow =
        Method("eng.getSystemUpdateWindow", Unit.serializer(), SystemUpdateWindowState.serializer())
    val EngStartCmdSrv = Method("eng.startCmdSrv", Unit.serializer(), Unit.serializer())
    val EngStopCmdSrv = Method("eng.stopCmdSrv", Unit.serializer(), Unit.serializer())
    val EngStopAdb = Method("eng.stopAdb", Unit.serializer(), Unit.serializer())
    val EngOpenPriv = Method("eng.openPriv", PackageParams.serializer(), PrivInfo.serializer())
    val EngClosePriv = Method("eng.closePriv", PackageParams.serializer(), Unit.serializer())
    val EngPrivWhoami = Method("eng.privWhoami", PackageParams.serializer(), Identity.serializer())
    val EngWriteFile =
        Method("eng.writeFile", PackageWriteParams.serializer(), WriteFileResult.serializer())
    val EngReadFile =
        Method("eng.readFile", PackageFileParams.serializer(), ReadFileResult.serializer())

    val EngDeviceInfo = Method("eng.deviceInfo", Unit.serializer(), DeviceInfo.serializer())
    /** Configuration pushed by the boot installer; [ErrorCode.NOT_FOUND] without bootstrap. */
    val EngBootstrapConfig =
        Method("eng.bootstrapConfig", Unit.serializer(), BootstrapConfig.serializer())
    /** Progress of the bootstrap this eng started, if any. */
    val EngBootstrapStatus =
        Method("eng.bootstrapStatus", Unit.serializer(), BootstrapStatus.serializer())
    val EngMdmUpsert = Method("eng.mdmUpsert", MdmApp.serializer(), MdmWriteResult.serializer())
    val EngMdmRemove =
        Method("eng.mdmRemove", PackageParams.serializer(), MdmDeleteResult.serializer())
    val EngMdmPackages = Method("eng.mdmPackages", Unit.serializer(), MdmPackages.serializer())
    val EngMdmRemote = Method("eng.mdmRemote", MdmRemoteApp.serializer(), MdmRemoteResult.serializer())
    /** Applies the assistant component and hides tekit from the OEM app store. */
    val EngHideSelf = Method("eng.hideSelf", Unit.serializer(), Unit.serializer())
    val EngReboot = Method("eng.reboot", Unit.serializer(), Unit.serializer())
    /** App confirms that its own VPN has taken over and finishes bootstrap. */
    val EngBootstrapComplete = Method("eng.bootstrapComplete", Unit.serializer(), Unit.serializer())
}

object Events {
    val TopologyChanged = EventType("eng.topology", TopologySnapshot.serializer())
}
