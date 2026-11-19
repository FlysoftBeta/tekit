package app.tekit.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement

class Method<P, R>(
    val name: String,
    val params: KSerializer<P>,
    val result: KSerializer<R>,
)

class EventType<P>(val name: String, val payload: KSerializer<P>)

// Common to every daemon.

@Serializable
data class PingResult(val role: Role, val pid: Int, val uid: Int, val uptimeMs: Long)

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

// cmdsrv

/** cmdsrv resolves the package UID itself; callers never pass UIDs. */
@Serializable data class OpenPrivParams(val packageName: String)

@Serializable data class PrivInfo(val packageName: String, val uid: Int, val pid: Int)

@Serializable data class PackageParams(val packageName: String)

@Serializable
data class ForwardParams(val packageName: String, val method: String, val params: JsonElement)

@Serializable
enum class PrivState {
    @SerialName("starting") STARTING,
    @SerialName("online") ONLINE,
    @SerialName("exited") EXITED,
}

@Serializable
data class PrivStateEvent(
    val packageName: String,
    val uid: Int,
    val state: PrivState,
    val pid: Int?,
    val exitCode: Int?,
)

// cmdsrvpriv

@Serializable data class Identity(val uid: Int, val gid: Int, val pid: Int)

@Serializable data class WriteFileParams(val path: String, val content: String)

@Serializable data class WriteFileResult(val path: String, val bytes: Long)

@Serializable data class ReadFileParams(val path: String)

@Serializable data class ReadFileResult(val path: String, val content: String)

// eng, facing the App

@Serializable
data class PackageFileParams(val packageName: String, val path: String)

@Serializable
data class PackageWriteParams(val packageName: String, val path: String, val content: String)

@Serializable
data class PingReport(val nodeId: String, val result: PingResult?, val rttMs: Long?, val error: RpcError?)

object Methods {
    val Ping = Method("ping", Unit.serializer(), PingResult.serializer())
    val Shutdown = Method("shutdown", Unit.serializer(), Unit.serializer())

    val AdbResolveUid =
        Method("adb.resolveUid", ResolveUidParams.serializer(), ResolveUidResult.serializer())


    val CmdSrvOpenPriv = Method("cmdsrv.openPriv", OpenPrivParams.serializer(), PrivInfo.serializer())
    val CmdSrvClosePriv = Method("cmdsrv.closePriv", PackageParams.serializer(), Unit.serializer())
    val CmdSrvListPriv =
        Method("cmdsrv.listPriv", Unit.serializer(), ListSerializer(PrivInfo.serializer()))
    /** Forwards [ForwardParams.method] to the cmdsrvpriv of [ForwardParams.packageName]. */
    val CmdSrvForward =
        Method("cmdsrv.forward", ForwardParams.serializer(), JsonElement.serializer())

    val PrivWhoami = Method("priv.whoami", Unit.serializer(), Identity.serializer())
    val PrivWriteFile =
        Method("priv.writeFile", WriteFileParams.serializer(), WriteFileResult.serializer())
    val PrivReadFile =
        Method("priv.readFile", ReadFileParams.serializer(), ReadFileResult.serializer())
    val PrivMdmUpsert = Method("priv.mdmUpsert", MdmApp.serializer(), MdmRowResult.serializer())
    val PrivMdmRemove =
        Method("priv.mdmRemove", PackageParams.serializer(), MdmDeleteCount.serializer())
    val PrivMdmPackages = Method("priv.mdmPackages", Unit.serializer(), MdmPackages.serializer())

    val EngTopology = Method("eng.topology", Unit.serializer(), TopologySnapshot.serializer())
    val EngPingAll =
        Method("eng.pingAll", Unit.serializer(), ListSerializer(PingReport.serializer()))
    val EngResolveUid =
        Method("eng.resolveUid", PackageParams.serializer(), ResolveUidResult.serializer())
    val EngSetAlwaysOnVpn = Method("eng.setAlwaysOnVpn", AlwaysOnVpn.serializer(), Unit.serializer())
    val EngGetAlwaysOnVpn = Method("eng.getAlwaysOnVpn", Unit.serializer(), AlwaysOnVpn.serializer())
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
    val EngReboot = Method("eng.reboot", Unit.serializer(), Unit.serializer())
    /** App confirms that its own VPN has taken over; eng stops the boot network and finishes bootstrap. */
    val EngBootstrapComplete = Method("eng.bootstrapComplete", Unit.serializer(), Unit.serializer())
}

object Events {
    val PrivStateChanged = EventType("cmdsrv.privState", PrivStateEvent.serializer())
    val TopologyChanged = EventType("eng.topology", TopologySnapshot.serializer())
}
