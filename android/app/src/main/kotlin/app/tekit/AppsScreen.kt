package app.tekit

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.protocol.BootstrapPhase
import app.tekit.protocol.BootstrapStatus
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import java.util.Locale

@Composable
internal fun AppsScreen(
    viewModel: ProductViewModel,
    engConnected: Boolean,
    modifier: Modifier = Modifier,
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val config = ui.config
    val selfPackage = LocalContext.current.packageName
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (config == null) {
            item {
                SetupCard(
                    serverUrl = ui.serverUrl,
                    action = ui.configAction,
                    engConnected = engConnected,
                    onServerUrl = viewModel::setServerUrl,
                    onRegister = viewModel::register,
                )
            }
        } else {
            item {
                ConfigCard(
                    config = config,
                    action = ui.catalogAction,
                    onRefresh = viewModel::refresh,
                    onReconfigure = viewModel::requestReconfigure,
                )
            }
            if (ui.restartPending) {
                item { RestartCard(onReboot = viewModel::requestReboot) }
            }
            ui.bootstrap?.let { status ->
                if (status.phase != BootstrapPhase.COMPLETE) {
                    item {
                        BootstrapCard(
                            status = status,
                            action = ui.bootstrapAction,
                            onComplete = viewModel::completeBootstrap,
                        )
                    }
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.apps_title),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (!engConnected) {
                        Text(
                            stringResource(R.string.apps_activation_required),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            if (ui.catalogAction is ActionState.Failed) {
                item { ActionResult(ui.catalogAction) }
            }
            if (ui.managedAction is ActionState.Failed) {
                item {
                    val error = (ui.managedAction as ActionState.Failed).error
                    Text(
                        stringResource(R.string.apps_managed_error, error.message),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            val catalog = ui.catalog.filter { app ->
                app.packageName != config.selfPackage && app.packageName != selfPackage
            }
            if (catalog.isEmpty()) {
                item { Text(stringResource(R.string.apps_catalog_empty)) }
            } else {
                items(catalog, key = { it.packageName }) { app ->
                    AppRow(
                        app = app,
                        selected = app.packageName in ui.managed,
                        installed = app.packageName in ui.installed,
                        busy = app.packageName in ui.busy,
                        enabled = engConnected && ui.configAction != ActionState.Running,
                        onToggle = { viewModel.toggle(app) },
                    )
                }
            }
            item { ActionResult(ui.itemAction) }
        }
    }

    if (ui.reconfigure) {
        AlertDialog(
            onDismissRequest = viewModel::dismissReconfigure,
            title = { Text(stringResource(R.string.apps_reconfigure)) },
            text = { Text(stringResource(R.string.apps_reconfigure_hint)) },
            confirmButton = {
                TextButton(onClick = viewModel::reconfigure) {
                    Text(stringResource(R.string.apps_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissReconfigure) {
                    Text(stringResource(R.string.apps_cancel))
                }
            },
        )
    }
    if (ui.reboot) {
        AlertDialog(
            onDismissRequest = viewModel::dismissReboot,
            title = { Text(stringResource(R.string.apps_reboot)) },
            text = { Text(stringResource(R.string.apps_reboot_confirm)) },
            confirmButton = {
                TextButton(onClick = viewModel::reboot) {
                    Text(stringResource(R.string.apps_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissReboot) {
                    Text(stringResource(R.string.apps_cancel))
                }
            },
        )
    }
}

@Composable
private fun SetupCard(
    serverUrl: String,
    action: ActionState,
    engConnected: Boolean,
    onServerUrl: (String) -> Unit,
    onRegister: () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.apps_setup_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.apps_setup_hint), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = serverUrl,
                onValueChange = onServerUrl,
                label = { Text(stringResource(R.string.apps_server_url)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!engConnected) {
                Text(
                    stringResource(R.string.apps_activation_required),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Button(
                onClick = onRegister,
                enabled = engConnected && action != ActionState.Running && serverUrl.isNotBlank(),
            ) {
                Text(stringResource(R.string.apps_register))
            }
            ActionResult(action)
        }
    }
}

@Composable
private fun ConfigCard(
    config: DeviceConfig,
    action: ActionState,
    onRefresh: () -> Unit,
    onReconfigure: () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.apps_setup_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.apps_config_server, config.serverUrl))
            Text(stringResource(R.string.apps_config_token, config.token.take(8) + "…"))
            Text(stringResource(R.string.apps_config_self, config.selfPackage))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRefresh, enabled = action != ActionState.Running) {
                    Text(stringResource(R.string.apps_refresh))
                }
                TextButton(onClick = onReconfigure) {
                    Text(stringResource(R.string.apps_reconfigure))
                }
            }
        }
    }
}

@Composable
private fun RestartCard(onReboot: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.apps_restart_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.apps_restart_hint))
            Button(onClick = onReboot) {
                Text(stringResource(R.string.apps_reboot))
            }
        }
    }
}

@Composable
private fun BootstrapCard(status: BootstrapStatus, action: ActionState, onComplete: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.apps_bootstrap_phase, stringResource(status.phase.labelRes())),
                style = MaterialTheme.typography.titleSmall,
            )
            status.detail?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (status.phase == BootstrapPhase.APP_INSTALLED) {
                Button(onClick = onComplete, enabled = action != ActionState.Running) {
                    Text(stringResource(R.string.apps_bootstrap_complete))
                }
            }
            ActionResult(action)
        }
    }
}

@Composable
private fun AppRow(
    app: CatalogApp,
    selected: Boolean,
    installed: Boolean,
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
                Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(
                    app.packageName,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(
                        R.string.apps_version,
                        app.versionName,
                        app.versionCode,
                        String.format(Locale.ROOT, "%.1f MB", app.size / 1048576.0),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(if (installed) R.string.apps_installed else R.string.apps_not_installed),
                    color = if (installed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (busy) {
                Text(stringResource(R.string.apps_busy), style = MaterialTheme.typography.bodySmall)
            } else {
                Checkbox(checked = selected, onCheckedChange = { onToggle() }, enabled = enabled)
            }
        }
    }
}

@StringRes
private fun BootstrapPhase.labelRes(): Int = when (this) {
    BootstrapPhase.STARTING -> R.string.bootstrap_starting
    BootstrapPhase.NETWORK_READY -> R.string.bootstrap_network_ready
    BootstrapPhase.MDM_WRITTEN -> R.string.bootstrap_mdm_written
    BootstrapPhase.APP_INSTALLED -> R.string.bootstrap_app_installed
    BootstrapPhase.COMPLETE -> R.string.bootstrap_complete
    BootstrapPhase.FAILED -> R.string.bootstrap_failed
}
