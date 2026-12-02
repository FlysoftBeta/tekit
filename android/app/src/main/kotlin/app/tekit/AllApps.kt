package app.tekit

import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One launchable entry of the all-apps grid; [own] is the tekit console. */
internal data class LauncherApp(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap?,
    val own: Boolean,
)

/** The tekit console and every launcher activity's package. Blocking. */
internal fun loadLauncherApps(context: Context): List<LauncherApp> {
    val packageManager = context.packageManager
    val console = LauncherApp(
        packageName = context.packageName,
        label = context.getString(R.string.dock_console),
        icon = runCatchingIcon { packageManager.getApplicationIcon(context.packageName).toImageBitmap() },
        own = true,
    )
    val infos = try {
        packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
    } catch (failure: RuntimeException) {
        return listOf(console)
    }
    val others = infos
        .mapNotNull { info -> info.activityInfo?.applicationInfo }
        .filter { it.packageName != context.packageName }
        .distinctBy { it.packageName }
        .map { appInfo ->
            LauncherApp(
                packageName = appInfo.packageName,
                label = packageManager.getApplicationLabel(appInfo).toString(),
                icon = runCatchingIcon { packageManager.getApplicationIcon(appInfo).toImageBitmap() },
                own = false,
            )
        }
    return listOf(console) + others
}

/** A missing or broken icon is shown as the label's first letter. */
private inline fun runCatchingIcon(load: () -> ImageBitmap): ImageBitmap? = try {
    load()
} catch (failure: RuntimeException) {
    null
}

@Composable
internal fun AllAppsPanel(apps: AppGrid?, canPin: Boolean, actions: DockActions, onBack: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(apps, query) {
        val needle = query.trim().lowercase()
        val matches = { app: LauncherApp ->
            needle.isEmpty() || app.label.lowercase().contains(needle) || app.packageName.contains(needle)
        }
        apps?.let { AppGrid(it.pinned.filter(matches), it.others.filter(matches)) }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_back), contentDescription = stringResource(R.string.dock_back))
            }
            Text(
                stringResource(R.string.dock_all_apps),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
        TextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            placeholder = { Text(stringResource(R.string.dock_search)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedIndicatorColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        )
        when {
            filtered == null -> Placeholder(stringResource(R.string.dock_loading))
            filtered.pinned.isEmpty() && filtered.others.isEmpty() -> Placeholder(stringResource(R.string.dock_no_match))
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 96.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                section(R.string.dock_pinned, filtered.pinned, pinned = true, canPin, actions)
                section(R.string.dock_all_apps, filtered.others, pinned = false, canPin, actions)
            }
        }
    }
}

private fun LazyGridScope.section(
    @StringRes title: Int,
    apps: List<LauncherApp>,
    pinned: Boolean,
    canPin: Boolean,
    actions: DockActions,
) {
    if (apps.isEmpty()) return
    item(key = title, span = { GridItemSpan(maxLineSpan) }) {
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .animateItem()
                .padding(start = 4.dp, top = 8.dp),
        )
    }
    items(apps, key = { it.packageName }) { app ->
        AppEntry(app, pinned, canPin, actions, Modifier.animateItem())
    }
}

/** Tap launches the app; a long press offers pinning and its system settings page. */
@Composable
private fun AppEntry(
    app: LauncherApp,
    pinned: Boolean,
    canPin: Boolean,
    actions: DockActions,
    modifier: Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(onClick = { actions.launch(app) }, onLongClick = { menu = true })
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (canPin) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (pinned) R.string.dock_unpin else R.string.dock_pin)) },
                    onClick = {
                        menu = false
                        actions.setPinned(app, !pinned)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dock_app_info)) },
                onClick = {
                    menu = false
                    actions.appInfo(app.packageName)
                },
            )
        }
        AppIcon(app.icon, app.label, size = 52)
        Spacer(Modifier.size(6.dp))
        Text(
            text = app.label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(72.dp),
        )
    }
}

/** An app icon, or the label's first letter on a tinted tile when there is none. */
@Composable
internal fun AppIcon(icon: ImageBitmap?, label: String, size: Int) {
    if (icon != null) {
        Image(bitmap = icon, contentDescription = null, modifier = Modifier.size(size.dp))
    } else {
        Box(
            modifier = Modifier
                .size(size.dp)
                .clip(RoundedCornerShape((size / 4).dp))
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label.take(1),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
internal fun Placeholder(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}
