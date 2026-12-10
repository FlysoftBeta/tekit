package app.tekit.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.R
import app.tekit.state.ActionState
import app.tekit.state.AppItem
import app.tekit.state.AppListUiState
import app.tekit.state.AppListUpdateState
import app.tekit.state.AppListViewModel
import app.tekit.state.SystemdConnection
import app.tekit.state.connected

@Composable
internal fun AppsScreen(apps: AppListViewModel) {
    val state by apps.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) apps.reload()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val daemonConnected = connection.connected
    var confirmUninstall by remember { mutableStateOf<AppItem?>(null) }
    LocalInstallDialog(
        state = state.local,
        onConfirm = apps::confirmLocalInstall,
        onCancel = apps::cancelLocalInstall,
    )
    (state.update as? AppListUpdateState.Review)?.let { review ->
        AppListReviewDialog(
            review = review.review,
            blocklist = review.blocklist,
            blocklistError = review.blocklistError,
            onSaveBlocklist = apps::saveAppListBlocklist,
            onConfirm = apps::confirmAppList,
            onDismiss = apps::dismissAppList,
        )
    }
    confirmUninstall?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmUninstall = null },
            title = { Text(stringResource(R.string.apps_uninstall_title, item.name)) },
            text = { Text(stringResource(R.string.apps_uninstall_text)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmUninstall = null
                        apps.uninstall(item)
                    },
                ) {
                    Text(stringResource(R.string.apps_uninstall), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item { Messages(state = state, onDismiss = apps::dismissMessages) }
        if (state.items.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.apps_empty),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 32.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        items(state.items, key = { it.packageName }) { item ->
            AppRow(
                app = item,
                busy = item.packageName in state.busy,
                canUninstall = daemonConnected,
                onUninstall = { confirmUninstall = item },
            )
            HorizontalDivider(Modifier.padding(start = 72.dp))
        }
    }
}

/** The outcome of the last install/uninstall and system app-list sync, until dismissed. */
@Composable
private fun Messages(state: AppListUiState, onDismiss: () -> Unit) {
    val update = state.update
    val updateText = when (update) {
        AppListUpdateState.Planning -> stringResource(R.string.apps_update_list_planning)
        AppListUpdateState.Applying -> stringResource(R.string.apps_update_list_applying)
        is AppListUpdateState.Done -> update.message
        is AppListUpdateState.Failed -> update.error.message
        AppListUpdateState.Idle, is AppListUpdateState.Review -> null
    }
    val messages = listOfNotNull(updateText, state.managedError?.message)
    if (messages.isEmpty() && state.action == ActionState.Idle) return
    MessageBanner(
        onDismiss = onDismiss,
        error = update is AppListUpdateState.Failed || state.managedError != null,
    ) {
        messages.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        ActionFeedback(state.action)
    }
}

@Composable
private fun AppRow(app: AppItem, busy: Boolean, canUninstall: Boolean, onUninstall: () -> Unit) {
    ListItem(
        leadingContent = { AppIcon(app) },
        headlineContent = { Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(stringResource(R.string.apps_version, app.versionName ?: "?", app.versionCode))
        },
        trailingContent = when {
            busy -> {
                { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
            }
            canUninstall -> {
                {
                    TextButton(onClick = onUninstall) {
                        Text(stringResource(R.string.apps_uninstall), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            else -> null
        },
    )
}

@Composable
private fun AppIcon(app: AppItem) {
    val icon = app.icon
    if (icon != null) {
        Image(
            bitmap = icon,
            contentDescription = null,
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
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
