package app.tekit

import android.content.ClipData
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.tekit.protocol.Endpoints
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.NodeStatus
import app.tekit.protocol.Role
import app.tekit.protocol.TopologySnapshot
import app.tekit.ui.StatusChip
import app.tekit.vpn.VpnState
import kotlinx.coroutines.launch

@Composable
internal fun TopologyScreen(
    state: EngState,
    vpnState: VpnState,
    apkPath: String,
    activation: ActivationState,
    onActivate: () -> Unit,
    onAccessibilitySettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot = state.topology
    val entries = remember(snapshot?.nodes) { treeEntries(snapshot?.nodes.orEmpty()) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when {
            state.connection == Connection.Disconnected -> activationCard(
                activation = activation,
                onActivate = onActivate,
                onAccessibilitySettings = onAccessibilitySettings,
                apkPath = apkPath,
            )
            snapshot != null -> topologyTree(snapshot, entries)
            else -> item {
                Text(
                    text = stringResource(R.string.topology_waiting),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        item {
            Text(
                text = stringResource(R.string.topology_app),
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        item { VpnNode(vpnState) }
    }
}

private fun LazyListScope.activationCard(
    activation: ActivationState,
    onActivate: () -> Unit,
    onAccessibilitySettings: () -> Unit,
    apkPath: String,
) {
    item {
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.activation_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.activation_hint), style = MaterialTheme.typography.bodyMedium)
                activation.message?.let { message ->
                    Text(
                        message,
                        color = if (activation.step == ActivationStep.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!activation.accessibilityEnabled) {
                        Button(onClick = onAccessibilitySettings) {
                            Text(stringResource(R.string.activation_enable_accessibility))
                        }
                    } else {
                        val running = activation.step in runningSteps
                        Button(onClick = onActivate, enabled = !running) {
                            Text(
                                stringResource(
                                    if (activation.step == ActivationStep.FAILED) {
                                        R.string.activation_retry
                                    } else {
                                        R.string.activation_start
                                    },
                                ),
                            )
                        }
                    }
                }
                Text(
                    stringResource(R.string.activation_script_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    item {
        ManualCommand(
            label = stringResource(R.string.activation_manual),
            command = Endpoints.ENG_SCRIPT_PATH,
            hint = stringResource(R.string.activation_manual_hint),
        )
    }
    item {
        ManualCommand(
            label = stringResource(R.string.adb_launch_command),
            command = stringResource(R.string.launch_command, apkPath, Endpoints.ADB_MAIN),
        )
    }
}

private val runningSteps = setOf(
    ActivationStep.OPENING_ENGINEER_MODE,
    ActivationStep.DEBUG_LOG,
    ActivationStep.ADB_SHELL,
    ActivationStep.SCRIPT_PATH,
    ActivationStep.START,
    ActivationStep.WAITING_ENG,
)

@Composable
private fun ManualCommand(label: String, command: String, hint: String? = null) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, command)))
                        }
                    },
                ) {
                    Text(stringResource(R.string.copy_command))
                }
            }
            hint?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SelectionContainer {
                Text(
                    text = command,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

private data class TreeEntry(val node: NodeStatus, val depth: Int)

private fun treeEntries(nodes: List<NodeStatus>): List<TreeEntry> = buildList {
    val children = nodes.sortedBy { it.id }.groupBy { it.parent }
    fun appendChildren(parent: String?, depth: Int) {
        for (node in children[parent].orEmpty()) {
            add(TreeEntry(node, depth))
            appendChildren(node.id, depth + 1)
        }
    }
    appendChildren(null, 0)
}

private fun LazyListScope.topologyTree(snapshot: TopologySnapshot, entries: List<TreeEntry>) {
    item { TopologySummary(snapshot) }
    items(entries, key = { it.node.id }) { (node, depth) ->
        TopologyNode(node, Modifier.padding(start = 16.dp * depth))
    }
}

@Composable
private fun TopologySummary(snapshot: TopologySnapshot) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SummaryValue(
                R.string.topology_revision, snapshot.revision.toString(), Modifier.weight(1f),
            )
            SummaryValue(
                R.string.topology_node_count, snapshot.nodes.size.toString(), Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SummaryValue(label: Int, value: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun TopologyNode(node: NodeStatus, modifier: Modifier) {
    NodeRow(
        role = stringResource(node.role.labelRes()),
        id = node.id,
        state = node.state,
        detail = node.detail,
        modifier = modifier,
        pid = node.pid,
        uid = node.uid,
    )
}

@Composable
private fun VpnNode(state: VpnState) {
    val nodeState = when (state) {
        VpnState.Stopped -> NodeState.OFFLINE
        VpnState.Starting -> NodeState.STARTING
        is VpnState.Running -> NodeState.ONLINE
        is VpnState.Failed -> NodeState.FAILED
    }
    val detail = when (state) {
        is VpnState.Running -> stringResource(R.string.topology_vpn_running, state.mitmPort, state.controller)
        is VpnState.Failed -> state.message
        VpnState.Stopped, VpnState.Starting -> null
    }
    NodeRow(
        role = stringResource(R.string.topology_vpn_role),
        id = stringResource(R.string.topology_vpn_id),
        state = nodeState,
        stateLabel = state.labelRes(),
        detail = detail,
    )
}

@Composable
private fun NodeRow(
    role: String,
    id: String,
    state: NodeState,
    detail: String?,
    modifier: Modifier = Modifier,
    @StringRes stateLabel: Int = state.labelRes(),
    pid: Int? = null,
    uid: Int? = null,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(role, style = MaterialTheme.typography.titleSmall)
                    Text(id, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                NodeStateChip(state, stateLabel)
            }
            if (pid != null || uid != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pid?.let {
                        Text(stringResource(R.string.node_pid, it), style = MaterialTheme.typography.bodySmall)
                    }
                    uid?.let {
                        Text(stringResource(R.string.node_uid, it), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            detail?.let {
                Text(
                    text = it,
                    color = if (state == NodeState.FAILED) colors.error else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun NodeStateChip(state: NodeState, @StringRes label: Int) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (state) {
        NodeState.ONLINE -> colors.primaryContainer to colors.onPrimaryContainer
        NodeState.STARTING, NodeState.STOPPING -> colors.tertiaryContainer to colors.onTertiaryContainer
        NodeState.OFFLINE -> colors.surfaceVariant to colors.onSurfaceVariant
        NodeState.FAILED -> colors.errorContainer to colors.onErrorContainer
    }
    StatusChip(stringResource(label), container, content)
}

internal fun Role.labelRes(): Int = when (this) {
    Role.ENG -> R.string.role_eng
    Role.ADB -> R.string.role_adb
    Role.CMDSRV -> R.string.role_cmdsrv
    Role.CMDSRV_PRIV -> R.string.role_cmdsrvpriv
}

private fun NodeState.labelRes(): Int = when (this) {
    NodeState.ONLINE -> R.string.node_online
    NodeState.STARTING -> R.string.node_starting
    NodeState.STOPPING -> R.string.node_stopping
    NodeState.OFFLINE -> R.string.node_offline
    NodeState.FAILED -> R.string.node_failed
}

@Preview(showBackground = true, widthDp = 400, heightDp = 560)
@Composable
private fun TopologyTreePreview() {
    val nodes = listOf(
        NodeStatus(NodeIds.CMDSRV, Role.CMDSRV, NodeIds.ENG, NodeState.ONLINE, 403, 0, null),
        NodeStatus(NodeIds.ENG, Role.ENG, null, NodeState.ONLINE, 401, 0, null),
        NodeStatus(NodeIds.ADB, Role.ADB, NodeIds.ENG, NodeState.OFFLINE, null, null, null),
        NodeStatus(
            NodeIds.priv(Endpoints.APP_PACKAGE), Role.CMDSRV_PRIV, NodeIds.CMDSRV,
            NodeState.STARTING, null, 10100, null,
        ),
    )
    MaterialTheme {
        Surface {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                topologyTree(TopologySnapshot(3, nodes), treeEntries(nodes))
                item { VpnNode(VpnState.Running("127.0.0.1:9097", "", 12345)) }
            }
        }
    }
}
