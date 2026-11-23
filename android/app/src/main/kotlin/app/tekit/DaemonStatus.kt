package app.tekit

import app.tekit.protocol.NodeState

/** The Daemon state the Home status card shows: the Binder link plus the topology it publishes. */
internal sealed interface DaemonStatus {
    data object Disconnected : DaemonStatus

    data object Connected : DaemonStatus

    data class Abnormal(val detail: String?) : DaemonStatus
}

internal fun EngState.daemonStatus(): DaemonStatus {
    if (connection !is Connection.Connected) return DaemonStatus.Disconnected
    val failed = topology?.nodes?.firstOrNull { it.state == NodeState.FAILED } ?: return DaemonStatus.Connected
    return DaemonStatus.Abnormal(failed.detail ?: failed.id)
}
