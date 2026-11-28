package app.tekit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ui.ActionFeedback

@Composable
internal fun AppsScreen(apps: AppListViewModel) {
    val state by apps.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { apps.refreshLocal() }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) apps.refreshLocal()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val daemonConnected = connection.connection is Connection.Connected
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ListHeader(
                count = state.items.size,
                loading = state.loading,
                refreshEnabled = !state.loading,
                onRefresh = apps::refresh,
            )
        }
        item {
            UpdateListCard(
                update = state.update,
                daemonConnected = daemonConnected,
                onUpdate = apps::updateAppList,
            )
        }
        state.catalogError?.let { error ->
            item {
                Text(
                    text = stringResource(R.string.apps_catalog_error, error.message),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        state.subscriptionError?.let { error ->
            item {
                Text(
                    text = stringResource(R.string.apps_subscription_error, error.message),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (state.items.isEmpty() && !state.loading) {
            item {
                Text(
                    text = stringResource(R.string.apps_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        items(state.items, key = { it.packageName }) { item ->
            AppRow(
                app = item,
                state = state,
                daemonConnected = daemonConnected,
                onToggle = { apps.toggle(item) },
            )
        }
        if (!daemonConnected) {
            item {
                Text(
                    text = stringResource(R.string.apps_daemon_required),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (state.items.isNotEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.apps_restart_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        item { ActionFeedback(state.action) }
    }
}

@Composable
private fun ListHeader(count: Int, loading: Boolean, refreshEnabled: Boolean, onRefresh: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.apps_count, count),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
        )
        if (loading) {
            Text(
                text = stringResource(R.string.apps_loading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        TextButton(onClick = onRefresh, enabled = refreshEnabled && !loading) {
            Text(stringResource(R.string.apps_refresh))
        }
    }
}

@Composable
private fun UpdateListCard(
    update: AppListUpdateState,
    daemonConnected: Boolean,
    onUpdate: () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.apps_update_list_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                )
                Button(onClick = onUpdate, enabled = daemonConnected && !update.running) {
                    Text(
                        stringResource(
                            if (update.running) R.string.apps_update_list_running else R.string.apps_update_list_action,
                        ),
                    )
                }
            }
            update.message?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            update.error?.let {
                Text(
                    text = it.message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun AppRow(
    app: AppItem,
    state: AppListUiState,
    daemonConnected: Boolean,
    onToggle: () -> Unit,
) {
    val action = state.actionFor(app)
    val busy = app.packageName in state.busy
    val enabled = !busy && daemonConnected
    val installed = app.installed
    val available = app.available
    val context = androidx.compose.ui.platform.LocalContext.current
    val sourcesText = app.sources.joinToString(" · ") { context.getString(it.label) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AppIcon(app)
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
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (busy) {
                    Text(stringResource(R.string.apps_busy), style = MaterialTheme.typography.bodySmall)
                } else if (action != AppAction.NONE) {
                    ActionButton(action = action, enabled = enabled, onClick = onToggle)
                }
            }
            Text(
                text = if (installed == null) {
                    stringResource(R.string.apps_not_installed)
                } else {
                    stringResource(
                        R.string.apps_installed_version,
                        installed.versionName ?: "?",
                        installed.versionCode,
                    )
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (available != null) {
                Text(
                    text = stringResource(R.string.apps_available_version, available.versionName, available.versionCode),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = stringResource(R.string.apps_source, sourcesText),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            if (app.subscribed) {
                Text(
                    text = stringResource(R.string.apps_subscribed_state),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (action == AppAction.NONE && available == null && !app.subscribed) {
                Text(
                    text = stringResource(R.string.apps_no_subscription),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ActionButton(action: AppAction, enabled: Boolean, onClick: () -> Unit) {
    when (action) {
        AppAction.SUBSCRIBE -> Button(onClick = onClick, enabled = enabled) {
            Text(stringResource(R.string.apps_subscribe))
        }
        AppAction.UPDATE -> Button(onClick = onClick, enabled = enabled) {
            Text(stringResource(R.string.apps_update))
        }
        AppAction.REMOVE -> OutlinedButton(onClick = onClick, enabled = enabled) {
            Text(stringResource(R.string.apps_remove))
        }
        AppAction.NONE -> Unit
    }
}

@Composable
private fun AppIcon(app: AppItem) {
    val icon = app.icon
    if (icon != null) {
        Image(
            bitmap = icon,
            contentDescription = null,
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = app.name.take(1).ifEmpty { "?" }.uppercase(),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}
