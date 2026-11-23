package app.tekit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SectionCard
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.delay

@Composable
internal fun SettingsScreen(onBack: () -> Unit) {
    val settings: SettingsViewModel = viewModel()
    val state by settings.state.collectAsStateWithLifecycle()
    val updates: UpdateWindowViewModel = viewModel()
    val updatesState by updates.state.collectAsStateWithLifecycle()
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            DetailTopBar(R.string.settings_title, onBack) {
                TextButton(onClick = settings::save, enabled = !state.saving) {
                    Text(stringResource(R.string.settings_save))
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                CatalogSection(
                    state = state,
                    onEdit = settings::updateCatalog,
                    onAdd = settings::addCatalog,
                    onRemove = settings::removeCatalog,
                )
            }
            item {
                UpdateSection(
                    state = updatesState,
                    canEnable = engState.connection is Connection.Connected && vpnState is VpnState.Running,
                    onEnabledChange = updates::setEnabled,
                )
            }
            item { ActionFeedback(state.action) }
        }
    }
}

@Composable
private fun CatalogSection(
    state: SettingsUiState,
    onEdit: (Int, String) -> Unit,
    onAdd: () -> Unit,
    onRemove: (Int) -> Unit,
) {
    SectionCard(stringResource(R.string.settings_catalogs_title)) {
        Text(
            text = stringResource(R.string.settings_catalogs_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        if (state.catalogs.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_catalogs_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        state.catalogs.forEachIndexed { index, catalog ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = catalog,
                    onValueChange = { onEdit(index, it) },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.settings_catalog_placeholder)) },
                    singleLine = true,
                )
                IconButton(onClick = { onRemove(index) }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = stringResource(R.string.settings_catalog_remove),
                    )
                }
            }
        }
        TextButton(onClick = onAdd) {
            Text(stringResource(R.string.settings_catalogs_add))
        }
    }
}

@Composable
private fun UpdateSection(
    state: UpdateWindowUiState,
    canEnable: Boolean,
    onEnabledChange: (Boolean) -> Unit,
) {
    SectionCard(stringResource(R.string.settings_updates_title)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.settings_updates_hint),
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
                text = stringResource(R.string.settings_updates_requirement),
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
    return stringResource(R.string.settings_updates_remaining, seconds / 60, seconds % 60)
}
