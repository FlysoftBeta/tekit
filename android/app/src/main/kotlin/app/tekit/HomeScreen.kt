package app.tekit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.Endpoints
import app.tekit.protocol.NodeIds
import app.tekit.ui.ActionFeedback
import app.tekit.ui.SectionCard
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(onEnvironment: () -> Unit) {
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val environment: EnvironmentViewModel = viewModel()
    val environmentState by environment.state.collectAsStateWithLifecycle()
    val updates: UpdateWindowViewModel = viewModel()
    val updatesState by updates.state.collectAsStateWithLifecycle()
    val apps: AppListViewModel = viewModel()
    val appsState by apps.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(Unit) { environment.refresh() }
    val engConnected = engState.connection is Connection.Connected
    val vpnRunning = vpnState is VpnState.Running
    val uid = engState.topology?.nodes?.firstOrNull { it.id == NodeIds.ENG }?.uid
    val engLabel = when {
        !engConnected -> stringResource(R.string.status_disconnected)
        uid != null -> stringResource(R.string.environment_eng_uid, uid)
        else -> stringResource(R.string.status_connected)
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    Text(
                        text = engLabel,
                        modifier = Modifier.padding(end = 16.dp),
                        color = if (engConnected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                StatusCard(
                    engConnected = engConnected,
                    vpnState = vpnState,
                    vpnAuthorized = !environmentState.vpnConsentRequired,
                    alwaysOn = environmentState.alwaysOnPackage == context.packageName,
                    lockdown = environmentState.lockdown,
                    updatesEnabled = updatesState.enabled,
                    onClick = onEnvironment,
                )
            }
            item {
                UpdateWindowCard(
                    state = updatesState,
                    canEnable = engConnected && vpnRunning,
                    onEnabledChange = updates::setEnabled,
                )
            }
            item {
                AppListHeader(
                    loading = appsState.loading,
                    refreshEnabled = appsState.configured && engConnected,
                    onRefresh = apps::refresh,
                )
            }
            appsState.catalogError?.let { error ->
                item {
                    Text(
                        text = stringResource(R.string.home_apps_catalog_error, error.message),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            appsState.managedError?.let { error ->
                item {
                    Text(
                        text = stringResource(R.string.home_apps_managed_error, error.message),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (!appsState.configured) {
                item { Text(stringResource(R.string.home_apps_unconfigured), style = MaterialTheme.typography.bodyMedium) }
            } else {
                val selfPackage = appsState.config?.selfPackage
                val catalog = appsState.catalog.filter {
                    it.packageName != selfPackage && it.packageName != Endpoints.APP_PACKAGE
                }
                if (catalog.isEmpty() && !appsState.loading) {
                    item { Text(stringResource(R.string.home_apps_empty), style = MaterialTheme.typography.bodyMedium) }
                } else {
                    items(catalog, key = { it.packageName }) { app ->
                        AppRow(
                            app = app,
                            subscribed = app.packageName in appsState.managed,
                            busy = app.packageName in appsState.busy,
                            enabled = engConnected,
                            onToggle = { apps.toggle(app) },
                        )
                    }
                }
                if (!engConnected) {
                    item {
                        Text(
                            text = stringResource(R.string.home_apps_activation_required),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (catalog.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.home_apps_restart_hint),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            item { ActionFeedback(appsState.action) }
        }
    }
}

@Composable
private fun StatusCard(
    engConnected: Boolean,
    vpnState: VpnState,
    vpnAuthorized: Boolean,
    alwaysOn: Boolean,
    lockdown: Boolean,
    updatesEnabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.home_status_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.home_status_detail),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            StatusLine(
                stringResource(R.string.home_status_eng),
                stringResource(if (engConnected) R.string.status_connected else R.string.status_disconnected),
            )
            StatusLine(
                stringResource(R.string.home_status_permission),
                stringResource(if (vpnAuthorized) R.string.status_authorized else R.string.status_unauthorized),
            )
            StatusLine(stringResource(R.string.home_status_vpn), stringResource(vpnState.labelRes()))
            StatusLine(
                stringResource(R.string.home_status_lockdown),
                stringResource(if (alwaysOn && lockdown) R.string.status_on else R.string.status_off),
            )
            StatusLine(
                stringResource(R.string.home_status_updates),
                stringResource(if (updatesEnabled) R.string.status_on else R.string.status_off),
            )
            if (vpnState is VpnState.Failed) {
                Text(vpnState.message, color = colors.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    Row {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun UpdateWindowCard(
    state: UpdateWindowUiState,
    canEnable: Boolean,
    onEnabledChange: (Boolean) -> Unit,
) {
    SectionCard(stringResource(R.string.home_updates_title)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.home_updates_hint),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            Switch(
                checked = state.enabled,
                onCheckedChange = onEnabledChange,
                enabled = (canEnable || state.enabled) && !state.busy,
            )
        }
        if (state.enabled) {
            remainingLabel(state.expiresAt)?.let {
                Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            }
        } else if (!canEnable) {
            Text(
                text = stringResource(R.string.home_updates_requirement),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        state.failure?.let { ActionFeedback(ActionState.Failed(it)) }
    }
}

@Composable
private fun remainingLabel(expiresAt: Long?): String? {
    var now by remember(expiresAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAt) {
        if (expiresAt == null) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    if (expiresAt == null) return null
    val seconds = ((expiresAt - now).coerceAtLeast(0) + 999) / 1_000
    return stringResource(R.string.home_updates_remaining, seconds / 60, seconds % 60)
}

@Composable
private fun AppListHeader(loading: Boolean, refreshEnabled: Boolean, onRefresh: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.home_apps_title),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
        )
        if (loading) {
            Text(
                text = stringResource(R.string.home_apps_loading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        TextButton(onClick = onRefresh, enabled = refreshEnabled && !loading) {
            Text(stringResource(R.string.home_apps_refresh))
        }
    }
}

@Composable
private fun AppRow(
    app: CatalogApp,
    subscribed: Boolean,
    busy: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = app.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = app.packageName,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(R.string.home_apps_version, app.versionName, app.versionCode),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (busy) {
                Text(stringResource(R.string.home_apps_busy), style = MaterialTheme.typography.bodySmall)
            } else {
                Switch(checked = subscribed, onCheckedChange = { onToggle() }, enabled = enabled)
            }
        }
    }
}
