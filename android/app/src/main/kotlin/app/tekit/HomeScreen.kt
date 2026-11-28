package app.tekit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

@Composable
internal fun HomeScreen(
    apps: AppListViewModel,
    onApps: () -> Unit,
    onEnvironment: () -> Unit,
) {
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val appsState by apps.state.collectAsStateWithLifecycle()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatusCard(
                state = connection,
                vpnState = vpnState,
                onDaemon = onEnvironment,
            )
        }
        item {
            AppsSummaryCard(
                count = appsState.items.size,
                subscribed = appsState.items.count { it.subscribed },
                loading = appsState.loading,
                onClick = onApps,
            )
        }
    }
}

@Composable
private fun StatusCard(state: SystemdState, vpnState: VpnState, onDaemon: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val connected = state.connection is Connection.Connected
    val (container, content) = when {
        !connected -> colors.errorContainer to colors.onErrorContainer
        vpnState is VpnState.Running -> colors.primaryContainer to colors.onPrimaryContainer
        else -> colors.secondaryContainer to colors.onSecondaryContainer
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.home_status_title), style = MaterialTheme.typography.titleMedium)
            StatusRow(
                label = stringResource(R.string.home_status_daemon),
                value = daemonValue(state),
                onClick = onDaemon,
            )
            Text(
                text = rootdValue(state),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(R.string.home_status_vpn_value, stringResource(vpnState.labelRes())),
                style = MaterialTheme.typography.bodySmall,
            )
            (vpnState as? VpnState.Failed)?.let {
                Text(it.message, style = MaterialTheme.typography.bodySmall)
            }
            if (connected && state.status == null) {
                Text(
                    text = stringResource(R.string.home_status_pending),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun daemonValue(state: SystemdState): String {
    val status = state.status
    return when {
        state.connection !is Connection.Connected -> stringResource(R.string.daemon_status_disconnected)
        status != null -> stringResource(R.string.home_daemon_connected, status.uid, status.pid)
        else -> stringResource(R.string.daemon_status_connected)
    }
}

@Composable
private fun rootdValue(state: SystemdState): String {
    val rootd = state.status?.rootd
    return when {
        state.connection !is Connection.Connected -> stringResource(R.string.home_rootd_disconnected)
        rootd == null -> stringResource(R.string.home_rootd_disconnected)
        else -> stringResource(R.string.home_rootd_connected, rootd.pid, rootd.helpers.size)
    }
}

@Composable
private fun StatusRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(value, style = MaterialTheme.typography.titleSmall)
        Text("›", modifier = Modifier.padding(start = 6.dp), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun AppsSummaryCard(count: Int, subscribed: Int, loading: Boolean, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.home_apps_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = if (loading && count == 0) {
                        stringResource(R.string.home_apps_loading)
                    } else {
                        stringResource(R.string.home_apps_summary, count, subscribed)
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                "›",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
