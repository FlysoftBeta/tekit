package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class NodeState {
    @SerialName("offline") OFFLINE,
    @SerialName("starting") STARTING,
    @SerialName("online") ONLINE,
    @SerialName("stopping") STOPPING,
    @SerialName("failed") FAILED,
    @SerialName("unavailable") UNAVAILABLE,
}

object NodeIds {
    const val ENG = "eng"
    const val ADB = "adb"
    const val CMDSRV = "cmdsrv"
    private const val PRIV_PREFIX = "priv:"

    fun priv(packageName: String): String = PRIV_PREFIX + packageName
}

@Serializable
data class NodeStatus(
    val id: String,
    val role: Role,
    val parent: String?,
    val state: NodeState,
    val pid: Int?,
    val uid: Int?,
    val detail: String?,
)

/** Immutable view of the whole daemon topology, owned and published by eng. */
@Serializable
data class TopologySnapshot(val mode: WorkMode, val revision: Long, val nodes: List<NodeStatus>)
