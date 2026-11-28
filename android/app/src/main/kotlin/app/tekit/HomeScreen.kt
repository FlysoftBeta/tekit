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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

@Composable
internal fun HomeScreen(
    apps: AppListViewModel,
    permission: PermissionGateUiState,
    onFix: () -> Unit,
    onApps: () -> Unit,
) {
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val appsState by apps.state.collectAsStateWithLifecycle()
    val connected = connection.connection is Connection.Connected
    val rootdPresent = connection.status == null || connection.status?.rootd != null
    val vpnOk = vpnState is VpnState.Running || vpnState is VpnState.Starting
    val permissionsOk = permission.snapshot?.satisfied == true && permission.error == null
    val working = permissionsOk && connected && rootdPresent && vpnOk
    val managed = appsState.items.count { it.managed }
    val installed = appsState.items.count { it.managed && it.installed != null }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatusCard(working = working, onFix = onFix)
        }
        item {
            AppsSummaryCard(
                count = managed,
                installed = installed,
                loading = appsState.loading,
                onClick = onApps,
            )
        }
    }
}

@Composable
private fun StatusCard(working: Boolean, onFix: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val container = if (working) colors.secondaryContainer else colors.errorContainer
    val content = if (working) colors.onSecondaryContainer else colors.onErrorContainer
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (working) Modifier else Modifier.clickable(onClick = onFix)),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.home_status_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(
                    if (working) R.string.home_status_working else R.string.home_status_abnormal,
                ),
                style = MaterialTheme.typography.headlineSmall,
            )
        }
    }
}

@Composable
private fun AppsSummaryCard(count: Int, installed: Int, loading: Boolean, onClick: () -> Unit) {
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
                        stringResource(R.string.home_apps_summary, installed, count)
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
