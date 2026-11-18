package app.tekit.daemon.eng

import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Membership
import app.tekit.protocol.Modes
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.NodeStatus
import app.tekit.protocol.PrivState
import app.tekit.protocol.PrivStateEvent
import app.tekit.protocol.Role
import app.tekit.protocol.TopologySnapshot
import app.tekit.protocol.WorkMode
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

internal class Supervisor(val mode: WorkMode) {
    private data class State(
        val adb: NodeStatus,
        val cmdSrv: NodeStatus,
        val privs: Map<String, NodeStatus>,
    )

    private val eng = NodeStatus(
        NodeIds.ENG, Role.ENG, null, NodeState.ONLINE, DaemonEnv.pid, DaemonEnv.uid, null,
    )
    private var state = State(
        NodeStatus(NodeIds.ADB, Role.ADB, NodeIds.ENG, NodeState.OFFLINE, null, null, null),
        NodeStatus(
            NodeIds.CMDSRV, Role.CMDSRV, NodeIds.ENG,
            if (Modes.membership(mode, Role.CMDSRV) == Membership.UNAVAILABLE) {
                NodeState.UNAVAILABLE
            } else {
                NodeState.OFFLINE
            },
            null, null, null,
        ),
        emptyMap(),
    )
    private val snapshots = MutableStateFlow(toSnapshot(0))
    val snapshot: StateFlow<TopologySnapshot> = snapshots.asStateFlow()
    // StateFlow conflates updates; Binder listeners need each revision in order.
    private val changes = Channel<TopologySnapshot>(Channel.UNLIMITED)
    val snapshotChanges = changes.receiveAsFlow()

    fun adbOnline(pid: Int, uid: Int) = update {
        copy(adb = adb.copy(state = NodeState.ONLINE, pid = pid, uid = uid, detail = null))
    }

    fun adbOffline(detail: String?) = update {
        copy(adb = adb.copy(state = NodeState.OFFLINE, pid = null, uid = null, detail = detail))
    }

    fun cmdSrv(state: NodeState, pid: Int? = null, uid: Int? = null, detail: String? = null) = update {
        val stopping = state == NodeState.STOPPING
        copy(cmdSrv = cmdSrv.copy(
            state = state,
            pid = pid ?: cmdSrv.pid.takeIf { stopping },
            uid = uid ?: cmdSrv.uid.takeIf { stopping },
            detail = detail,
        ))
    }

    fun privChanged(event: PrivStateEvent) = update {
        val id = NodeIds.priv(event.packageName)
        when (event.state) {
            PrivState.STARTING, PrivState.ONLINE -> {
                val state = if (event.state == PrivState.STARTING) NodeState.STARTING else NodeState.ONLINE
                val node = NodeStatus(id, Role.CMDSRV_PRIV, NodeIds.CMDSRV, state, event.pid, event.uid, null)
                copy(privs = privs + (id to node))
            }
            PrivState.EXITED -> copy(privs = privs - id)
        }
    }

    fun clearPrivs() = update { copy(privs = emptyMap()) }

    @Synchronized
    private fun update(transform: State.() -> State) {
        val next = state.transform()
        if (next != state) {
            state = next
            val snapshot = toSnapshot(snapshots.value.revision + 1)
            snapshots.value = snapshot
            changes.trySend(snapshot).getOrThrow()
        }
    }

    private fun toSnapshot(revision: Long): TopologySnapshot {
        val nodes = buildList {
            add(eng)
            add(state.adb)
            add(state.cmdSrv)
            addAll(state.privs.values)
        }
        return TopologySnapshot(mode, revision, nodes)
    }
}
