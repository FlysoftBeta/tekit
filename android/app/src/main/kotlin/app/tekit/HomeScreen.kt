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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.protocol.NodeIds
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

@Composable
internal fun HomeScreen(
    apps: AppListViewModel,
    onApps: () -> Unit,
    onProxy: () -> Unit,
    onEnvironment: () -> Unit,
    onSettings: () -> Unit,
) {
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val environment: EnvironmentViewModel = viewModel()
    val environmentState by environment.state.collectAsStateWithLifecycle()
    val updates: UpdateWindowViewModel = viewModel()
    val updatesState by updates.state.collectAsStateWithLifecycle()
    val appsState by apps.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { environment.refresh() }
    val setup = environmentState.vpnSetup
    val vpnLabel = when {
        setup == null -> stringResource(R.string.home_vpn_checking)
        !setup.ready -> stringResource(R.string.home_vpn_unconfigured)
        else -> stringResource(vpnState.labelRes())
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatusCard(
                daemon = engState.daemonStatus(),
                engUid = engState.topology?.nodes?.firstOrNull { it.id == NodeIds.ENG }?.uid,
                vpnLabel = vpnLabel,
                vpnRunning = vpnState is VpnState.Running,
                vpnFailure = (vpnState as? VpnState.Failed)?.message,
                updatesEnabled = updatesState.enabled,
                onDaemon = onEnvironment,
                onVpn = onProxy,
                onUpdates = onSettings,
            )
        }
        item {
            AppsSummaryCard(
                count = appsState.items.size,
                managed = appsState.managed.size,
                loading = appsState.loading,
                onClick = onApps,
            )
        }
    }
}

@Composable
private fun StatusCard(
    daemon: DaemonStatus,
    engUid: Int?,
    vpnLabel: String,
    vpnRunning: Boolean,
    vpnFailure: String?,
    updatesEnabled: Boolean,
    onDaemon: () -> Unit,
    onVpn: () -> Unit,
    onUpdates: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when {
        daemon is DaemonStatus.Disconnected || daemon is DaemonStatus.Abnormal ->
            colors.errorContainer to colors.onErrorContainer
        vpnRunning -> colors.primaryContainer to colors.onPrimaryContainer
        else -> colors.secondaryContainer to colors.onSecondaryContainer
    }
    val daemonLabel = when (daemon) {
        DaemonStatus.Disconnected -> stringResource(R.string.daemon_status_disconnected)
        DaemonStatus.Connected -> stringResource(R.string.daemon_status_connected)
        is DaemonStatus.Abnormal -> stringResource(R.string.daemon_status_abnormal)
    }
    Card(
        onClick = onVpn,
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
                value = daemonLabel,
                onClick = onDaemon,
            )
            if (daemon is DaemonStatus.Connected && engUid != null) {
                Text(
                    text = stringResource(R.string.environment_daemon_uid, engUid),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            StatusRow(
                label = stringResource(R.string.home_status_vpn),
                value = vpnLabel,
                onClick = onVpn,
            )
            StatusRow(
                label = stringResource(R.string.home_status_updates),
                value = stringResource(if (updatesEnabled) R.string.status_on else R.string.status_off),
                onClick = onUpdates,
            )
            vpnFailure?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            if (daemon is DaemonStatus.Abnormal && daemon.detail != null) {
                Text(daemon.detail, style = MaterialTheme.typography.bodySmall)
            }
        }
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
private fun AppsSummaryCard(count: Int, managed: Int, loading: Boolean, onClick: () -> Unit) {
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
                        stringResource(R.string.home_apps_summary, count, managed)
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
