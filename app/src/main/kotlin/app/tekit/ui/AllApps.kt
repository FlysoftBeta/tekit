package app.tekit.ui

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import app.tekit.R
import app.tekit.protocol.Endpoints
import app.tekit.protocol.DockSplitSide
import app.tekit.dock.AppGrid
import app.tekit.dock.BLUETOOTH_SHORTCUT

/** One launchable entry of the all-apps grid; [own] is the tekit console. */
internal data class LauncherApp(
    /** The entry's identity: a package, or [BLUETOOTH_SHORTCUT]. */
    val packageName: String,
    val label: String,
    val icon: ImageBitmap?,
    val own: Boolean,
)

/** The tekit console, the Bluetooth shortcut and every launcher activity's package. Blocking. */
internal fun loadLauncherApps(context: Context): List<LauncherApp> {
    val packageManager = context.packageManager
    val console = LauncherApp(
        packageName = context.packageName,
        label = context.getString(R.string.dock_console),
        icon = runCatchingIcon { packageManager.getApplicationIcon(context.packageName).toImageBitmap() },
        own = true,
    )
    val bluetooth = LauncherApp(
        packageName = BLUETOOTH_SHORTCUT,
        label = context.getString(R.string.device_bluetooth),
        icon = runCatchingIcon { ContextCompat.getDrawable(context, R.drawable.ic_shortcut_bluetooth)?.toImageBitmap() },
        own = false,
    )
    val infos = try {
        packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
    } catch (failure: RuntimeException) {
        return listOf(console, bluetooth)
    }
    val others = infos
        .mapNotNull { info -> info.activityInfo?.applicationInfo }
        .filter {
            it.packageName != context.packageName &&
                it.packageName != Endpoints.ENGINEER_MODE_PACKAGE
        }
        .distinctBy { it.packageName }
        .map { appInfo ->
            LauncherApp(
                packageName = appInfo.packageName,
                label = packageManager.getApplicationLabel(appInfo).toString(),
                icon = runCatchingIcon { packageManager.getApplicationIcon(appInfo).toImageBitmap() },
                own = false,
            )
        }
    return listOf(console, bluetooth) + others
}

/** A missing or broken icon is shown as the label's first letter. */
private inline fun runCatchingIcon(load: () -> ImageBitmap?): ImageBitmap? = try {
    load()
} catch (failure: RuntimeException) {
    null
}

@Composable
internal fun AllAppsPanel(
    apps: AppGrid?,
    canPin: Boolean,
    actions: DockActions,
    focusControl: (@Composable () -> Unit)?,
    splitDrag: DockSplitDrag?,
    @StringRes title: Int,
    onBack: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(apps, query) {
        val needle = query.trim().lowercase()
        val matches = { app: LauncherApp ->
            needle.isEmpty() || app.label.lowercase().contains(needle) || app.packageName.contains(needle)
        }
        apps?.let { AppGrid(it.pinned.filter(matches), it.others.filter(matches)) }
    }
    val gridState = rememberLazyGridState()
    var gridCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // The local order while a pin is dragged; nil means the history's order.
    var dragOrder by remember(apps, query) { mutableStateOf<List<LauncherApp>?>(null) }
    var dragging by remember { mutableStateOf<String?>(null) }
    var startOrder by remember { mutableStateOf<List<LauncherApp>>(emptyList()) }
    var slots by remember { mutableStateOf<List<DragSlot>>(emptyList()) }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(TekitIcons.Back, contentDescription = stringResource(R.string.dock_back))
            }
            Text(
                stringResource(title),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            focusControl?.invoke()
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
            else -> {
                val pinned = dragOrder ?: filtered.pinned
                // Reordering a search result would not say where the app lands in the full list.
                val drag = if (canPin && query.isBlank()) {
                    PinnedDrag(
                        dragging = dragging,
                        onStart = { packageName ->
                            dragging = packageName
                            startOrder = pinned
                            dragOrder = pinned
                            slots = gridState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                                val key = info.key as? String ?: return@mapNotNull null
                                if (pinned.none { it.packageName == key }) return@mapNotNull null
                                DragSlot(key, info.offset.x, info.offset.y, info.size.width, info.size.height)
                            }
                        },
                        onMove = { windowPosition ->
                            val order = dragOrder
                            val packageName = dragging
                            val coordinates = gridCoordinates
                            if (order != null && packageName != null && coordinates != null) {
                                val point = coordinates.windowToLocal(windowPosition)
                                val slot = slots.firstOrNull { it.contains(point) }
                                // Slots keep their place while the tiles move, so a pointer in one
                                // cell always means the same position.
                                val target = slot?.let { dropped ->
                                    startOrder.indexOfFirst { it.packageName == dropped.packageName }
                                } ?: -1
                                val from = order.indexOfFirst { it.packageName == packageName }
                                if (target >= 0 && from >= 0 && target != from) {
                                    dragOrder = order.toMutableList().apply { add(target, removeAt(from)) }
                                }
                            }
                        },
                        onEnd = {
                            val order = dragOrder
                            if (order != null && order.map { it.packageName } != startOrder.map { it.packageName }) {
                                actions.reorderPinned(order.map { it.packageName })
                            }
                            dragging = null
                            startOrder = emptyList()
                            slots = emptyList()
                        },
                    )
                } else {
                    null
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 96.dp),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    state = gridState,
                    userScrollEnabled = dragging == null,
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { gridCoordinates = it },
                ) {
                    section(R.string.dock_pinned, pinned, pinned = true, canPin, actions, splitDrag, drag)
                    section(R.string.dock_all_apps, filtered.others, pinned = false, canPin, actions, splitDrag)
                }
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
    splitDrag: DockSplitDrag?,
    drag: PinnedDrag? = null,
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
        AppEntry(app, pinned, canPin, actions, splitDrag, drag, Modifier.animateItem())
    }
}

/** The pinned order while one is dragged; [dragging] is the package under the finger. */
private class PinnedDrag(
    val dragging: String?,
    val onStart: (String) -> Unit,
    val onMove: (Offset) -> Unit,
    val onEnd: () -> Unit,
)

/** The grid cell a pin occupied when its drag began, in grid coordinates. */
private data class DragSlot(
    val packageName: String,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
) {
    fun contains(point: Offset): Boolean =
        point.x >= left && point.x < left + width && point.y >= top && point.y < top + height
}

/** Tap launches the app; a long press pins or unpins it. Pinned apps also carry a drag handle. */
@Composable
private fun AppEntry(
    app: LauncherApp,
    pinned: Boolean,
    canPin: Boolean,
    actions: DockActions,
    splitDrag: DockSplitDrag?,
    drag: PinnedDrag?,
    modifier: Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val dragging = drag?.dragging == app.packageName
    val split = splitDrag?.takeIf { app.packageName.isDockSplitApp() }
    val canFloat = actions.canFloat(app.packageName)
    val splitGesture = if (split == null) Modifier else dockSplitGesture(
        split, app.icon, { menu = true }, { actions.split(app, it) },
        onFloat = if (canFloat) { { actions.openFloating(app, compact = true) } } else null,
    )
    Box(modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .then(
                    if (dragging) {
                        Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    } else {
                        Modifier
                    },
                )
                .then(splitGesture)
                .combinedClickable(
                    onClick = { actions.launch(app) },
                    onLongClick = if ((canPin || canFloat) && split == null) {
                        { menu = true }
                    } else {
                        null
                    },
                )
                .padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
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
        if (drag != null) {
            PinnedDragHandle(
                onStart = { drag.onStart(app.packageName) },
                onMove = drag.onMove,
                onEnd = drag.onEnd,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 2.dp, end = 2.dp),
            )
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (canFloat) DropdownMenuItem(
                text = { Text(stringResource(R.string.floating_title)) },
                onClick = {
                    menu = false
                    actions.openFloating(app)
                },
            )
            if (split != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.dock_split)) },
                onClick = {
                    menu = false
                    actions.split(app, DockSplitSide.START)
                },
            )
            if (canPin) DropdownMenuItem(
                text = { Text(stringResource(if (pinned) R.string.dock_unpin else R.string.dock_pin)) },
                onClick = {
                    menu = false
                    actions.setPinned(app, !pinned)
                },
            )
        }
    }
}

/** The grip of a pinned tile; dragging it reorders the pinned section. */
@Composable
private fun PinnedDragHandle(
    onStart: () -> Unit,
    onMove: (Offset) -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val start by rememberUpdatedState(onStart)
    val move by rememberUpdatedState(onMove)
    val end by rememberUpdatedState(onEnd)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Box(
        modifier = modifier
            .size(28.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f), CircleShape)
            .onGloballyPositioned { coordinates = it }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { start() },
                    onDrag = { change, _ ->
                        change.consume()
                        coordinates?.let { move(it.localToWindow(change.position)) }
                    },
                    onDragEnd = { end() },
                    onDragCancel = { end() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            TekitIcons.Drag,
            contentDescription = stringResource(R.string.dock_reorder),
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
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

/** Renders any drawable into a Compose bitmap so installed and packaged icons look the same. */
internal fun Drawable.toImageBitmap(): ImageBitmap {
    if (this is BitmapDrawable) return bitmap.asImageBitmap()
    val width = intrinsicWidth.takeIf { it > 0 } ?: 96
    val height = intrinsicHeight.takeIf { it > 0 } ?: 96
    val bitmap = createBitmap(width, height)
    setBounds(0, 0, width, height)
    draw(Canvas(bitmap))
    return bitmap.asImageBitmap()
}
