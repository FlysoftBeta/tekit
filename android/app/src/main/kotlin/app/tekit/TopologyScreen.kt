package app.tekit

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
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
import app.tekit.protocol.WorkMode
import app.tekit.ui.StatusChip
import kotlinx.coroutines.launch

@Composable
internal fun TopologyScreen(state: EngState, apkPath: String, modifier: Modifier = Modifier) {
    val snapshot = state.topology
    when {
        state.connection == Connection.Disconnected -> LaunchInstructions(apkPath, modifier)
        snapshot != null -> TopologyTree(snapshot, modifier)
        else -> Text(
            text = stringResource(R.string.topology_waiting),
            modifier = modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun LaunchInstructions(apkPath: String, modifier: Modifier) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.eng_launch_instructions),
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        item {
            LaunchCommand(stringResource(R.string.eng_launch_command), apkPath, Endpoints.ENG_MAIN)
        }
        item {
            LaunchCommand(stringResource(R.string.adb_launch_command), apkPath, Endpoints.ADB_MAIN)
        }
    }
}

@Composable
private fun LaunchCommand(label: String, apkPath: String, mainClass: String) {
    val command = stringResource(R.string.launch_command, apkPath, mainClass)
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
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

@Composable
private fun TopologyTree(snapshot: TopologySnapshot, modifier: Modifier = Modifier) {
    val entries = remember(snapshot.nodes) { treeEntries(snapshot.nodes) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { TopologySummary(snapshot) }
        items(entries, key = { it.node.id }) { (node, depth) ->
            TopologyNode(node, Modifier.padding(start = 16.dp * depth))
        }
    }
}

@Composable
private fun TopologySummary(snapshot: TopologySnapshot) {
    Card(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SummaryValue(
                R.string.topology_mode, stringResource(snapshot.mode.labelRes()), Modifier.weight(1f),
            )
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
    val colors = MaterialTheme.colorScheme
    OutlinedCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(node.role.labelRes()),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        node.id,
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                NodeStateChip(node.state)
            }
            if (node.pid != null || node.uid != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    node.pid?.let {
                        Text(
                            stringResource(R.string.node_pid, it),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    node.uid?.let {
                        Text(
                            stringResource(R.string.node_uid, it),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            node.detail?.let {
                Text(
                    text = it,
                    color = if (node.state == NodeState.FAILED) colors.error else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun NodeStateChip(state: NodeState) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (state) {
        NodeState.ONLINE -> colors.primaryContainer to colors.onPrimaryContainer
        NodeState.STARTING, NodeState.STOPPING -> colors.tertiaryContainer to colors.onTertiaryContainer
        NodeState.OFFLINE -> colors.surfaceVariant to colors.onSurfaceVariant
        NodeState.FAILED -> colors.errorContainer to colors.onErrorContainer
        NodeState.UNAVAILABLE -> colors.surfaceVariant to colors.onSurfaceVariant.copy(alpha = 0.38f)
    }
    StatusChip(stringResource(state.labelRes()), container, content)
}

internal fun WorkMode.labelRes(): Int = when (this) {
    WorkMode.ROOT -> R.string.mode_root
    WorkMode.ADB -> R.string.mode_adb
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
    NodeState.UNAVAILABLE -> R.string.node_unavailable
}

@Preview(showBackground = true, widthDp = 400, heightDp = 420)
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
        Surface { TopologyTree(TopologySnapshot(WorkMode.ROOT, 3, nodes)) }
    }
}
