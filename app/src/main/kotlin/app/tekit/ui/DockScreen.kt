package app.tekit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.R
import app.tekit.dock.AppGrid
import app.tekit.dock.BLUETOOTH_SHORTCUT
import app.tekit.dock.DockBoard
import app.tekit.dock.DockCard
import app.tekit.dock.DockCardState
import app.tekit.dock.DockTasks
import app.tekit.dock.DockUiState
import app.tekit.dock.Elapsed
import app.tekit.dock.TileColor
import app.tekit.dock.TileGrid
import app.tekit.dock.TileLayout
import app.tekit.dock.TileSize
import app.tekit.dock.iconKey
import app.tekit.focus.FocusDockControl
import app.tekit.focus.FocusStore
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Wide windows use the horizontal board. Compact windows use a vertical task grid and
 * bottom controls. The second-app picker fills its split pane with the launcher surface.
 */
@Composable
internal fun DockScreen(
    state: DockUiState,
    actions: DockActions,
    focus: FocusStore,
    inPane: Boolean,
    secondPanePicker: Boolean,
    canStartSplit: Boolean,
) {
    val focusRecord by focus.records.collectAsStateWithLifecycle()
    val focusControl: (@Composable () -> Unit)? = if (focusRecord.enabled) {
        { FocusDockControl(focusRecord, focus) }
    } else null
    var visible by remember { mutableStateOf(secondPanePicker) }
    var leaving by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(secondPanePicker) }
    val splitDrag = remember { DockSplitDrag() }
    val drag = splitDrag.takeIf { canStartSplit && state.tasks is DockTasks.Ready }
    val paneState = remember(state, inPane) {
        if (inPane) state.withSplitApps() else state
    }
    val currentTasks by rememberUpdatedState(state.tasks)
    // The panel slides in at its final size; a slow daemon does not hold it back for long.
    LaunchedEffect(Unit) {
        if (!secondPanePicker) {
            withTimeoutOrNull(PREPARE_MS) { snapshotFlow { currentTasks }.first { it !is DockTasks.Loading } }
        }
        visible = !leaving
    }
    LaunchedEffect(leaving) {
        if (leaving) {
            visible = false
            delay(EXIT_MS.toLong())
            actions.dismiss()
        }
    }
    BackHandler { if (expanded) expanded = false else leaving = true }

    val scrim by animateFloatAsState(if (visible) 0.36f else 0f, tween(EXIT_MS), label = "scrim")
    val expansion by animateFloatAsState(
        if (expanded) 1f else 0f,
        spring(dampingRatio = 0.9f, stiffness = 500f),
        label = "sheet",
    )
    if (!secondPanePicker) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrim))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    leaving = true
                },
        )
    }
    val background = if (secondPanePicker) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent
    BoxWithConstraints(
        Modifier.fillMaxSize().background(background).clipToBounds().onSizeChanged { splitDrag.size = it },
    ) {
        val floating = !secondPanePicker && maxWidth >= FLOATING_MIN_WIDTH
        val compact = inPane || maxHeight > maxWidth || !floating
        val area = if (floating) {
            Modifier
                .windowInsetsPadding(WindowInsets.systemBars)
                .padding(horizontal = 24.dp, vertical = 16.dp)
        } else {
            Modifier
        }
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .then(if (expanded) Modifier.imePadding() else Modifier)
                .then(area),
            contentAlignment = Alignment.BottomCenter,
        ) {
            // A narrow panel pads itself for the navigation bar.
            val inset = if (floating) 0.dp else WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val chrome = HANDLE_HEIGHT + PANEL_BOTTOM + inset
            val maxRows = ((maxHeight * COLLAPSED_FRACTION - chrome + TILE_GAP) / (BLOCK + TILE_GAP))
                .toInt().coerceIn(1, MAX_BLOCK_ROWS)
            val panelWidth = when {
                secondPanePicker -> maxWidth
                compact -> minOf(maxWidth, MAX_COMPACT_PANEL_WIDTH)
                else -> minOf(maxWidth, MAX_PANEL_WIDTH)
            }
            val padding = if (floating) FLOATING_PADDING else NARROW_PADDING
            val sideWidth = when {
                focusControl != null -> 112.dp
                floating -> 88.dp
                else -> 76.dp
            }
            val board = (paneState.tasks as? DockTasks.Ready)?.board
            val contentWidth = panelWidth - padding * 2 - sideWidth - SIDE_GAP
            val layout = remember(board, contentWidth, maxRows, compact) {
                if (compact) null else board?.let { DockLayout.of(it, contentWidth, maxRows) }
            }
            val compactLayout = if (compact) {
                CompactDockLayout.measure(panelWidth - padding * 2, board?.cards?.size ?: 0)
            } else null
            val collapsedWidth = when {
                compact -> panelWidth
                layout == null || board?.cards.isNullOrEmpty() -> minOf(panelWidth, MESSAGE_PANEL_WIDTH)
                else -> panelWidth - (contentWidth - layout.width).coerceAtLeast(0.dp)
            }
            val collapsedHeight = if (compactLayout != null) {
                val heightFraction = if (maxHeight < 400.dp) COLLAPSED_FRACTION else COMPACT_COLLAPSED_FRACTION
                minOf(maxHeight * heightFraction, chrome + compactLayout.height)
            } else {
                minOf(maxHeight, chrome + blockSpan((layout?.grid?.rows ?: 1) * 2))
            }
            AnimatedVisibility(
                visible = visible,
                enter = if (secondPanePicker) EnterTransition.None
                    else slideInVertically(tween(260)) { it } + fadeIn(tween(200)),
                exit = if (secondPanePicker) ExitTransition.None
                    else slideOutVertically(tween(EXIT_MS)) { it } + fadeOut(tween(EXIT_MS)),
            ) {
                val shownWidth by animateDpAsState(collapsedWidth, label = "dock-width")
                val shownHeight by animateDpAsState(collapsedHeight, label = "dock-height")
                DockPanel(
                    floating = floating,
                    expanded = expanded,
                    launcher = secondPanePicker,
                    modifier = if (secondPanePicker) Modifier.fillMaxSize() else Modifier
                        .width(lerp(shownWidth, panelWidth, expansion))
                        .height(lerp(shownHeight, maxHeight, expansion)),
                ) {
                    Box(Modifier.weight(1f)) {
                        AnimatedContent(
                            targetState = expanded,
                            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                            label = "dock-content",
                        ) { showAll ->
                            if (showAll) {
                                AllAppsPanel(
                                    apps = paneState.apps,
                                    onBack = { expanded = false },
                                    canPin = state.canPin,
                                    actions = actions,
                                    focusControl = focusControl,
                                    splitDrag = drag,
                                    title = if (secondPanePicker) R.string.dock_split_choose else R.string.dock_all_apps,
                                )
                            } else if (compactLayout != null) {
                                CompactRecentPanel(
                                    state = paneState,
                                    actions = actions,
                                    layout = compactLayout,
                                    focusControl = focusControl,
                                    onAllApps = { expanded = true },
                                    splitDrag = drag,
                                    canCloseAll = !inPane,
                                )
                            } else {
                                RecentPanel(
                                    state = paneState,
                                    actions = actions,
                                    layout = layout,
                                    sideWidth = sideWidth,
                                    focusControl = focusControl,
                                    onAllApps = { expanded = true },
                                    splitDrag = drag,
                                    canCloseAll = !inPane,
                                )
                            }
                        }
                    }
                }
            }
        }
        drag?.let { DockSplitTargets(it) }
    }
}

internal fun String.isDockSplitApp(): Boolean =
    this != Endpoints.APP_PACKAGE && this != BLUETOOTH_SHORTCUT && this != Endpoints.ENGINEER_MODE_PACKAGE

private fun DockUiState.withSplitApps(): DockUiState {
    val ready = tasks as? DockTasks.Ready
    return copy(
        tasks = if (ready == null) tasks else DockTasks.Ready(
            DockBoard(ready.board.previous?.takeIf { it.packageName.isDockSplitApp() },
                ready.board.others.filter { it.packageName.isDockSplitApp() }),
        ),
        apps = apps?.let { AppGrid(it.pinned.filter { app -> app.packageName.isDockSplitApp() },
            it.others.filter { app -> app.packageName.isDockSplitApp() }) },
    )
}

/**
 * The panel surface. On a tablet it floats inside the system bars with fully rounded corners; on
 * a narrow screen it is an edge-to-edge bottom sheet that pads itself for the system bars. It
 * swallows taps so they do not reach the scrim behind it.
 */
@Composable
private fun DockPanel(
    floating: Boolean,
    expanded: Boolean,
    launcher: Boolean,
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val insets = when {
        floating -> Modifier
        launcher || expanded -> Modifier
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
        else -> Modifier.windowInsetsPadding(WindowInsets.navigationBars)
    }
    Surface(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
        ) {},
        shape = when {
            launcher -> RectangleShape
            floating -> RoundedCornerShape(32.dp)
            else -> RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        },
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = if (launcher) 0.dp else 2.dp,
        shadowElevation = if (launcher) 0.dp else 16.dp,
    ) {
        Column(
            insets.padding(horizontal = if (floating) FLOATING_PADDING else NARROW_PADDING),
        ) {
            if (!launcher) Handle()
            content()
        }
    }
}

/** What the dock asks its host to do. */
internal interface DockActions {
    fun open(card: DockCard)
    /** Closes a task card's tasks; forgets a recent card's app. */
    fun close(card: DockCard)
    /** Closes the card's tasks and forgets its app. */
    fun forget(card: DockCard)
    /** Closes every task the dock shows; recent cards stay. */
    fun closeAll()
    fun launch(app: LauncherApp)
    fun split(card: DockCard, side: DockSplitSide)
    fun split(app: LauncherApp, side: DockSplitSide)
    fun setPinned(app: LauncherApp, pinned: Boolean)
    /** Gives the pinned apps the given order. */
    fun reorderPinned(order: List<String>)
    fun dismiss()
}

@Composable
private fun Handle() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = 36.dp, height = 4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
    }
}

@Composable
private fun CompactRecentPanel(
    state: DockUiState,
    actions: DockActions,
    layout: CompactDockLayout,
    focusControl: (@Composable () -> Unit)?,
    onAllApps: () -> Unit,
    splitDrag: DockSplitDrag?,
    canCloseAll: Boolean,
) {
    val cards = (state.tasks as? DockTasks.Ready)?.board?.cards.orEmpty()
    val now = remember(state.tasks) { System.currentTimeMillis() }
    Column(
        Modifier.fillMaxSize().padding(bottom = PANEL_BOTTOM),
        verticalArrangement = Arrangement.spacedBy(TILE_GAP),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            RecentTasksContent(state.tasks) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(layout.columns),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(TILE_GAP),
                    verticalArrangement = Arrangement.spacedBy(TILE_GAP),
                ) {
                    items(cards, key = { it.key }) { card ->
                        TaskTile(
                            card = card,
                            form = TileForm.COMPACT,
                            state = state,
                            now = now,
                            actions = actions,
                            splitDrag = splitDrag,
                            modifier = Modifier.fillMaxWidth().height(layout.cardHeight),
                            horizontalDismiss = true,
                        )
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = COMPACT_TOOLBAR_HEIGHT),
            horizontalArrangement = Arrangement.spacedBy(TILE_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(
                onClick = onAllApps,
                modifier = Modifier.heightIn(min = COMPACT_TOOLBAR_HEIGHT),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) {
                Icon(TekitIcons.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.dock_all_apps), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.weight(1f))
            focusControl?.invoke()
            if (canCloseAll) {
                CloseAllButton(
                    cards = cards,
                    onClick = actions::closeAll,
                    modifier = Modifier.heightIn(min = COMPACT_TOOLBAR_HEIGHT),
                )
            }
        }
    }
}

private data class CompactDockLayout(val columns: Int, val cardHeight: Dp, val height: Dp) {
    companion object {
        fun measure(width: Dp, cards: Int): CompactDockLayout {
            val columns = ((width + TILE_GAP) / (COMPACT_MIN_CARD_WIDTH + TILE_GAP)).toInt().coerceIn(1, 5)
            val cardWidth = (width - TILE_GAP * (columns - 1)) / columns
            val cardHeight = (cardWidth * 1.15f).coerceIn(112.dp, 148.dp)
            val rows = ((cards + columns - 1) / columns).coerceIn(1, 2)
            val nextRow = if (cards > rows * columns) COMPACT_SCROLL_PREVIEW + TILE_GAP else 0.dp
            val height = (cardHeight + TILE_GAP) * rows + COMPACT_TOOLBAR_HEIGHT + nextRow
            return CompactDockLayout(columns, cardHeight, height)
        }
    }
}

@Composable
private fun RecentPanel(
    state: DockUiState,
    actions: DockActions,
    layout: DockLayout?,
    sideWidth: Dp,
    focusControl: (@Composable () -> Unit)?,
    onAllApps: () -> Unit,
    splitDrag: DockSplitDrag?,
    canCloseAll: Boolean,
) {
    val cards = (state.tasks as? DockTasks.Ready)?.board?.cards.orEmpty()
    val now = remember(state.tasks) { System.currentTimeMillis() }
    Row(
        Modifier
            .fillMaxSize()
            .padding(bottom = PANEL_BOTTOM),
    ) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            RecentTasksContent(state.tasks) {
                if (layout != null) TileBoard(layout, state, now, actions, splitDrag)
            }
        }
        Spacer(Modifier.width(SIDE_GAP))
        Column(Modifier.width(sideWidth)) {
            // One row leaves no height for the icon preview.
            val preview = state.apps.takeIf { (layout?.grid?.rows ?: 1) > 1 }
            AllAppsTile(
                preview,
                Modifier.weight(1f),
                compact = preview == null && focusControl != null,
                onClick = onAllApps,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                focusControl?.invoke()
                if (canCloseAll) CloseAllButton(
                    cards = cards,
                    onClick = actions::closeAll,
                    modifier = Modifier.weight(1f).height(if (focusControl == null) 32.dp else 48.dp),
                )
            }
        }
    }
}

@Composable
private fun RecentTasksContent(tasks: DockTasks, content: @Composable () -> Unit) {
    when (tasks) {
        DockTasks.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        }
        is DockTasks.Unavailable -> Placeholder(tasks.message)
        is DockTasks.Ready -> if (tasks.board.cards.isEmpty()) {
            Placeholder(stringResource(R.string.dock_empty))
        } else {
            content()
        }
    }
}

@Composable
private fun CloseAllButton(cards: List<DockCard>, onClick: () -> Unit, modifier: Modifier) {
    TextButton(
        onClick = onClick,
        enabled = cards.any { it.state is DockCardState.Task },
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) {
        Text(stringResource(R.string.dock_close_all), style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * The collapsed dock's measures: the previous task's tile leads the grid of the others. Beside
 * one row it is a wide tile, beside more it is tall and as high as the grid.
 */
private class DockLayout(val previous: DockCard?, val grid: TileGrid) {
    val previousForm: TileForm get() = if (grid.rows == 1) TileForm.WIDE else TileForm.TALL

    val previousWidth: Dp
        get() = if (grid.rows == 1) blockSpan(TileSize.WIDE.columns) else TALL_WIDTHS.getValue(grid.rows)

    /** Where the grid of the others starts. */
    val gridStart: Dp get() = if (previous == null) 0.dp else previousWidth + TILE_GAP

    val width: Dp get() = gridStart + blockSpan(grid.columns * 2).coerceAtLeast(0.dp)

    companion object {
        /** The fewest rows whose tiles fit [width]; past [maxRows] the tiles scroll. */
        fun of(board: DockBoard, width: Dp, maxRows: Int): DockLayout {
            var layout = of(board, 1)
            for (rows in 2..maxRows) {
                if (layout.width <= width) break
                layout = of(board, rows)
            }
            return layout
        }

        private fun of(board: DockBoard, rows: Int): DockLayout =
            DockLayout(board.previous, TileLayout.arrange(board.others, rows))
    }
}

/**
 * The previous task and the other tiles on their block grid, scrolling together; a tile that moves
 * or changes size glides to its new place.
 */
@Composable
private fun TileBoard(
    layout: DockLayout,
    state: DockUiState,
    now: Long,
    actions: DockActions,
    splitDrag: DockSplitDrag?,
) {
    val grid = layout.grid
    Box(
        Modifier
            .fillMaxSize()
            .horizontalScroll(rememberScrollState()),
    ) {
        Box(Modifier.size(layout.width.coerceAtLeast(0.dp), blockSpan(grid.rows * 2))) {
            layout.previous?.let { previous ->
                key(previous.key) {
                    val width by animateDpAsState(layout.previousWidth, label = "previous-width")
                    TaskTile(
                        card = previous,
                        form = layout.previousForm,
                        state = state,
                        now = now,
                        actions = actions,
                        splitDrag = splitDrag,
                        modifier = Modifier
                            .width(width)
                            .fillMaxHeight(),
                    )
                }
            }
            for (tile in grid.tiles) {
                key(tile.card.key) {
                    val x by animateDpAsState(layout.gridStart + HALF_STEP * tile.column, label = "tile-x")
                    val y by animateDpAsState(HALF_STEP * tile.row, label = "tile-y")
                    val width by animateDpAsState(blockSpan(tile.size.columns), label = "tile-width")
                    val height by animateDpAsState(blockSpan(tile.size.rows), label = "tile-height")
                    TaskTile(
                        card = tile.card,
                        form = when (tile.size) {
                            TileSize.SMALL -> TileForm.SMALL
                            TileSize.MEDIUM -> TileForm.MEDIUM
                            TileSize.WIDE -> TileForm.WIDE
                        },
                        state = state,
                        now = now,
                        actions = actions,
                        splitDrag = splitDrag,
                        modifier = Modifier
                            .offset(x, y)
                            .size(width, height),
                    )
                }
            }
        }
    }
}

/** How a tile draws itself; only the previous task's is tall, beside more than one row. */
private enum class TileForm { SMALL, MEDIUM, WIDE, TALL, COMPACT }

/** The extent of [halves] half blocks, without the gap after the last one. */
private fun blockSpan(halves: Int): Dp = HALF_STEP * halves - TILE_GAP

/**
 * A tile: the cropped screen fills it, and the icon, title and last use sit on a gradient of the
 * screen's color, or of the icon's when there is no screen. Tap opens it, a swipe across the
 * scrolling axis closes it, and a long press opens the menu. An app that is not running shows
 * a faded screen; its icon stays at full strength. A small tile is the icon alone.
 */
@Composable
private fun TaskTile(
    card: DockCard,
    form: TileForm,
    state: DockUiState,
    now: Long,
    actions: DockActions,
    splitDrag: DockSplitDrag?,
    modifier: Modifier = Modifier,
    horizontalDismiss: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    var menu by remember { mutableStateOf(false) }
    val dismissDistance = with(LocalDensity.current) { 48.dp.toPx() }
    val icon = state.icons[iconKey(card)]
    val split = splitDrag?.takeIf { card.packageName.isDockSplitApp() }
    val splitGesture = if (split == null) Modifier else dockSplitGesture(
        split, icon?.image, { menu = true }, { actions.split(card, it) },
    )
    val thumbnail = state.thumbnails[card.key]
    // A small tile is icon-only even when the card has a screen; only a shown screen tints it.
    val thumbnailTint = if (form == TileForm.SMALL) null else thumbnail?.tint
    val tint = TileColor.tileTint(thumbnailTint, icon?.seed)
    val dark = tint.dark ?: isSystemInDarkTheme()
    val colors = remember(tint.seed, dark) { TileColor.colors(tint.seed, dark) }
    val container by animateColorAsState(colors.container, label = "tile-container")
    val image = thumbnail?.image
    val running = (card.state as? DockCardState.Task)?.running == true
    Surface(
        modifier = modifier
            .graphicsLayer {
                if (horizontalDismiss) translationX = offset.value else translationY = offset.value
                alpha = 1f + (offset.value / (dismissDistance * 2)).coerceIn(-0.9f, 0f)
            }
            .pointerInput(card.key, horizontalDismiss) {
                val finishDrag: () -> Unit = {
                    scope.launch {
                        if (offset.value < -dismissDistance) {
                            offset.animateTo(-dismissDistance * 3, tween(160))
                            actions.close(card)
                            // A grid-launched app retains its recent card.
                            offset.snapTo(0f)
                        } else {
                            offset.animateTo(0f, spring(dampingRatio = 0.7f))
                        }
                    }
                }
                val cancelDrag: () -> Unit = { scope.launch { offset.animateTo(0f) } }
                val drag: (PointerInputChange, Float) -> Unit = { change, dragAmount ->
                    change.consume()
                    val next = offset.value + if (dragAmount > 0) dragAmount * 0.3f else dragAmount
                    scope.launch { offset.snapTo(next.coerceAtMost(dismissDistance)) }
                }
                if (horizontalDismiss) {
                    detectHorizontalDragGestures(onDragEnd = finishDrag, onDragCancel = cancelDrag, onHorizontalDrag = drag)
                } else {
                    detectVerticalDragGestures(onDragEnd = finishDrag, onDragCancel = cancelDrag, onVerticalDrag = drag)
                }
            },
        shape = RoundedCornerShape(if (form == TileForm.SMALL) 14.dp else 18.dp),
        color = container,
        contentColor = colors.content,
    ) {
        // One layer, so the rounded clip cannot let the screen bleed through the gradient at the edges.
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .then(splitGesture)
                .combinedClickable(
                    onClick = { actions.open(card) },
                    onLongClick = if (split == null) ({ menu = true }) else null,
                ),
        ) {
            if (form == TileForm.COMPACT) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        TileImage(card, running, icon?.image, image, compact = true)
                        if (image != null && icon != null) {
                            Box(Modifier.align(Alignment.TopStart).padding(6.dp)) {
                                AppIcon(icon.image, card.title, size = 22)
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                        LabelText(card, running, Elapsed.between(now, card.lastActiveAt), MaterialTheme.typography.labelLarge)
                    }
                }
            } else if (form == TileForm.SMALL) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .semantics { contentDescription = card.title },
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(icon?.image, card.title, size = 34)
                    RunningDot(
                        running,
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 4.dp),
                    )
                }
            } else {
                TileImage(card, running, icon?.image, image)
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.25f to container.copy(alpha = 0f),
                                0.64f to container.copy(alpha = 0.94f),
                                1f to container,
                            ),
                        ),
                )
                TileLabel(
                    card = card,
                    running = running,
                    icon = icon?.image.takeIf { image != null },
                    elapsed = Elapsed.between(now, card.lastActiveAt),
                    form = form,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
            CardMenu(card, expanded = menu, actions = actions, canSplit = split != null, onDismiss = { menu = false })
        }
    }
}

/** The tile's screen, or the app icon when there is none to show. */
@Composable
private fun TileImage(
    card: DockCard,
    running: Boolean,
    icon: ImageBitmap?,
    thumbnail: ImageBitmap?,
    compact: Boolean = false,
) {
    // A cached screen is there from the first frame; only a new one fades in.
    AnimatedContent(
        targetState = thumbnail,
        transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(160)) },
        label = "thumbnail",
    ) { image ->
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = thumbnailAlpha(running) },
            )
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(bottom = if (compact) 0.dp else 36.dp),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(icon, card.title, size = if (compact) 32 else 40)
            }
        }
    }
}

@Composable
private fun TileLabel(
    card: DockCard,
    running: Boolean,
    icon: ImageBitmap?,
    elapsed: Elapsed,
    form: TileForm,
    modifier: Modifier,
) {
    if (form == TileForm.TALL) {
        Column(modifier) {
            if (icon != null) {
                AppIcon(icon, card.title, size = 28)
                Spacer(Modifier.height(4.dp))
            }
            LabelText(card, running, elapsed, MaterialTheme.typography.titleSmall)
        }
    } else {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                AppIcon(icon, card.title, size = if (form == TileForm.WIDE) 28 else 22)
                Spacer(Modifier.width(6.dp))
            }
            val title = MaterialTheme.typography.run { if (form == TileForm.WIDE) titleSmall else labelMedium }
            LabelText(card, running, elapsed, title)
        }
    }
}

@Composable
private fun LabelText(card: DockCard, running: Boolean, elapsed: Elapsed, title: TextStyle) {
    Column {
        Text(
            card.title,
            style = title,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            RunningDot(running)
            Spacer(Modifier.width(5.dp))
            val lastUse = elapsedText(elapsed)
            Text(
                // The time comes first: a long application name is what gets cut off.
                card.subtitle?.let { stringResource(R.string.dock_last_use_app, lastUse, it) } ?: lastUse,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Filled while the app runs, hollow when it does not. */
@Composable
private fun RunningDot(running: Boolean, modifier: Modifier = Modifier) {
    val description = stringResource(if (running) R.string.dock_running else R.string.dock_not_running)
    val color = LocalContentColor.current
    Box(
        modifier
            .size(6.dp)
            .semantics { contentDescription = description }
            .then(
                if (running) Modifier.background(color, CircleShape) else Modifier.border(1.dp, color, CircleShape),
            ),
    )
}

private fun thumbnailAlpha(running: Boolean): Float = if (running) 1f else 0.45f

@Composable
private fun CardMenu(
    card: DockCard,
    expanded: Boolean,
    actions: DockActions,
    canSplit: Boolean,
    onDismiss: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (canSplit) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dock_split)) },
                onClick = {
                    onDismiss()
                    actions.split(card, DockSplitSide.START)
                },
            )
        }
        if (card.state is DockCardState.Task) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dock_close_task)) },
                onClick = {
                    onDismiss()
                    actions.close(card)
                },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.dock_forget)) },
            onClick = {
                onDismiss()
                actions.forget(card)
            },
        )
    }
}

/** The right-hand tile: a preview of four app icons that opens the full app grid. */
@Composable
private fun AllAppsTile(apps: AppGrid?, modifier: Modifier, compact: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val preview = apps?.let { it.pinned + it.others }.orEmpty().filterNot { it.own }.take(4)
            if (preview.size == 4) {
                for (row in preview.chunked(2)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (app in row) AppIcon(app.icon, app.label, size = 24)
                    }
                    Spacer(Modifier.height(6.dp))
                }
            } else {
                Icon(
                    TekitIcons.Apps,
                    contentDescription = null,
                    modifier = Modifier.size(if (compact) 24.dp else 32.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Spacer(Modifier.height(if (compact) 4.dp else 10.dp))
            Text(
                stringResource(R.string.dock_all_apps),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun elapsedText(elapsed: Elapsed): String = when (elapsed) {
    Elapsed.JustNow -> stringResource(R.string.dock_time_just_now)
    is Elapsed.Minutes -> stringResource(R.string.dock_time_minutes, elapsed.count)
    is Elapsed.Hours -> stringResource(R.string.dock_time_hours, elapsed.count)
    Elapsed.Yesterday -> stringResource(R.string.dock_time_yesterday)
    is Elapsed.Days -> stringResource(R.string.dock_time_days, elapsed.count)
}

/** A block is a medium tile; half a block plus its gap is the grid step. */
private val BLOCK = 120.dp
private val TILE_GAP = 8.dp
private val HALF_STEP = (BLOCK + TILE_GAP) / 2
private const val MAX_BLOCK_ROWS = 3

private val HANDLE_HEIGHT = 20.dp
private val PANEL_BOTTOM = 16.dp

/** The most of the height the collapsed dock takes. */
private const val COLLAPSED_FRACTION = 0.85f
private const val COMPACT_COLLAPSED_FRACTION = 0.62f

/** The width of the previous task's tall tile beside two and three rows. */
private val TALL_WIDTHS = mapOf(2 to 160.dp, 3 to 208.dp)
private val SIDE_GAP = 12.dp
private val FLOATING_PADDING = 24.dp
private val NARROW_PADDING = 16.dp

/** The panel's width while it has no tiles to show. */
private val MESSAGE_PANEL_WIDTH = 480.dp

/** From this width on (tablets) the dock floats with margins instead of spanning the screen. */
private val FLOATING_MIN_WIDTH = 600.dp
private val MAX_COMPACT_PANEL_WIDTH = 704.dp
private val COMPACT_MIN_CARD_WIDTH = 104.dp
private val COMPACT_TOOLBAR_HEIGHT = 48.dp
private val COMPACT_SCROLL_PREVIEW = 18.dp
private val MAX_PANEL_WIDTH = 1280.dp
private const val EXIT_MS = 200
private const val PREPARE_MS = 250L
