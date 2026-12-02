package app.tekit

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The dock: a panel over the current app. Collapsed it is one row of task tiles
 * and an all-apps tile on the right; the tile expands it to the full-height app grid. Tablets (the
 * target device) get a floating panel, narrow screens an edge-to-edge bottom sheet.
 */
@Composable
internal fun DockScreen(state: DockUiState, actions: DockActions) {
    var visible by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }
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
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = scrim))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                leaving = true
            },
    )
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val floating = maxWidth >= FLOATING_MIN_WIDTH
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
                .then(area),
            contentAlignment = Alignment.BottomCenter,
        ) {
            // A narrow panel pads itself for the navigation bar.
            val inset = if (floating) 0.dp else WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val collapsedHeight = minOf(maxHeight, COLLAPSED_HEIGHT + inset)
            AnimatedVisibility(
                visible = visible,
                enter = slideInVertically(tween(260)) { it } + fadeIn(tween(200)),
                exit = slideOutVertically(tween(EXIT_MS)) { it } + fadeOut(tween(EXIT_MS)),
            ) {
                DockPanel(
                    floating = floating,
                    expanded = expanded,
                    modifier = Modifier
                        .widthIn(max = MAX_PANEL_WIDTH)
                        .fillMaxWidth()
                        .height(lerp(collapsedHeight, maxHeight, expansion)),
                ) {
                    AnimatedContent(
                        targetState = expanded,
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                        label = "dock-content",
                    ) { showAll ->
                        if (showAll) {
                            AllAppsPanel(
                                apps = state.apps,
                                onBack = { expanded = false },
                                canPin = state.canPin,
                                actions = actions,
                            )
                        } else {
                            RecentPanel(
                                state = state,
                                actions = actions,
                                tileWidth = if (floating) 88.dp else 76.dp,
                                onAllApps = { expanded = true },
                            )
                        }
                    }
                }
            }
        }
    }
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
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val insets = when {
        floating -> Modifier
        expanded -> Modifier
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
        else -> Modifier.windowInsetsPadding(WindowInsets.navigationBars)
    }
    Surface(
        modifier = modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
        ) {},
        shape = if (floating) RoundedCornerShape(32.dp) else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp,
        shadowElevation = 16.dp,
    ) {
        Column(
            insets.padding(horizontal = if (floating) 24.dp else 16.dp),
        ) {
            Handle()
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
    fun appInfo(packageName: String)
    /** Closes every task; recent cards stay. */
    fun closeAll()
    fun launch(app: LauncherApp)
    fun setPinned(app: LauncherApp, pinned: Boolean)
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
private fun RecentPanel(state: DockUiState, actions: DockActions, tileWidth: Dp, onAllApps: () -> Unit) {
    val cards = (state.tasks as? DockTasks.Ready)?.cards.orEmpty()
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
            when (val tasks = state.tasks) {
                DockTasks.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                }
                is DockTasks.Unavailable -> Placeholder(tasks.message)
                is DockTasks.Ready -> if (tasks.cards.isEmpty()) {
                    Placeholder(stringResource(R.string.dock_empty))
                } else {
                    TaskRow(tasks.cards, state, actions)
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.width(tileWidth)) {
            AllAppsTile(state.apps, Modifier.weight(1f), onClick = onAllApps)
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = actions::closeAll,
                enabled = cards.any { it.state is DockCardState.Task },
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                Text(stringResource(R.string.dock_close_all), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun TaskRow(cards: List<DockCard>, state: DockUiState, actions: DockActions) {
    val now = remember(cards) { System.currentTimeMillis() }
    val configuration = LocalConfiguration.current
    val screenAspect = configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.coerceAtLeast(1)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A tile keeps the screen's shape, so snapshots fill it without letterboxing.
        val tileWidth = (maxHeight * screenAspect)
            .coerceIn(MIN_TILE_WIDTH, maxOf(MIN_TILE_WIDTH, maxWidth * 0.9f))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(TILE_SPACING),
            contentPadding = PaddingValues(end = 4.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(cards, key = { it.key }) { card ->
                TaskTile(
                    card = card,
                    icon = state.icons[iconKey(card)],
                    thumbnail = state.thumbnails[card.key],
                    tint = state.tints[card.key] ?: TileTint.Neutral,
                    elapsed = Elapsed.between(now, card.lastActiveAt),
                    actions = actions,
                    modifier = Modifier
                        .width(tileWidth)
                        .animateItem(),
                )
            }
        }
    }
}

/**
 * A tile: the screen fills it, and the icon, title and last use sit on a gradient of the tile's
 * own color. Tap opens it, the close button or an upward swipe closes it, a long press offers the
 * rest. A recent tile (no task) shows its kept screen desaturated.
 */
@Composable
private fun TaskTile(
    card: DockCard,
    icon: ImageBitmap?,
    thumbnail: ImageBitmap?,
    tint: TileTint,
    elapsed: Elapsed,
    actions: DockActions,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    var menu by remember { mutableStateOf(false) }
    val dismissDistance = with(LocalDensity.current) { 64.dp.toPx() }
    val dark = tint.dark ?: isSystemInDarkTheme()
    val colors = remember(tint.seed, dark) { TileColor.colors(tint.seed, dark) }
    val container by animateColorAsState(colors.container, label = "tile-container")
    val task = card.state as? DockCardState.Task
    // The current task's screen is right behind the dock.
    val image = thumbnail.takeUnless { task?.current == true }
    Surface(
        modifier = modifier
            .fillMaxHeight()
            .graphicsLayer {
                translationY = offset.value
                alpha = 1f + (offset.value / (dismissDistance * 2)).coerceIn(-0.9f, 0f)
            }
            .pointerInput(card.key) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        scope.launch {
                            if (offset.value < -dismissDistance) {
                                offset.animateTo(-size.height.toFloat(), tween(160))
                                actions.close(card)
                                // A grid-launched app's card stays as a recent card under the same item.
                                offset.snapTo(0f)
                            } else {
                                offset.animateTo(0f, spring(dampingRatio = 0.7f))
                            }
                        }
                    },
                    onDragCancel = { scope.launch { offset.animateTo(0f) } },
                ) { change, dragAmount ->
                    change.consume()
                    // Downward drags meet resistance; only an upward swipe closes.
                    val next = offset.value + if (dragAmount > 0) dragAmount * 0.3f else dragAmount
                    scope.launch { offset.snapTo(next.coerceAtMost(48f)) }
                }
            },
        shape = RoundedCornerShape(20.dp),
        color = container,
        contentColor = colors.content,
    ) {
        // One layer, so the rounded clip cannot let the screen bleed through the gradient at the edges.
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .combinedClickable(onClick = { actions.open(card) }, onLongClick = { menu = true }),
        ) {
            TileImage(card, icon, image)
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
                icon = icon.takeIf { image != null },
                elapsed = elapsed,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            )
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    // Fades out of the corner, so the icon stays readable without a visible shape.
                    .drawBehind {
                        val corner = Offset(size.width, 0f)
                        val radius = size.width * 1.6f
                        drawCircle(
                            Brush.radialGradient(
                                0f to container.copy(alpha = 0.6f),
                                1f to container.copy(alpha = 0f),
                                center = corner,
                                radius = radius,
                            ),
                            radius = radius,
                            center = corner,
                        )
                    }
                    .padding(4.dp),
            ) {
                IconButton(onClick = { actions.close(card) }, modifier = Modifier.size(36.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(
                            if (task != null) R.string.dock_close_task else R.string.dock_forget,
                        ),
                        modifier = Modifier.size(18.dp),
                        tint = colors.content,
                    )
                }
                CardMenu(card, expanded = menu, actions = actions, onDismiss = { menu = false })
            }
        }
    }
}

/** The tile's screen, or the app icon when there is none to show. */
@Composable
private fun TileImage(card: DockCard, icon: ImageBitmap?, thumbnail: ImageBitmap?) {
    val recent = card.state is DockCardState.Recent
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
                colorFilter = if (recent) DESATURATE else null,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = if (recent) 0.7f else 1f },
            )
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(bottom = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.graphicsLayer { alpha = if (recent) 0.6f else 1f }) {
                    AppIcon(icon, card.title, size = 48)
                }
            }
        }
    }
}

@Composable
private fun TileLabel(card: DockCard, icon: ImageBitmap?, elapsed: Elapsed, modifier: Modifier) {
    val task = card.state as? DockCardState.Task
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            AppIcon(icon, card.title, size = 28)
            Spacer(Modifier.width(8.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                card.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val lastUse = when {
                task == null -> stringResource(R.string.dock_not_running, elapsedText(elapsed))
                task.current -> stringResource(R.string.dock_current)
                else -> elapsedText(elapsed)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (task?.running == true) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(LocalContentColor.current),
                    )
                    Spacer(Modifier.width(5.dp))
                }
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
}

@Composable
private fun CardMenu(card: DockCard, expanded: Boolean, actions: DockActions, onDismiss: () -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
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
        DropdownMenuItem(
            text = { Text(stringResource(R.string.dock_app_info)) },
            onClick = {
                onDismiss()
                actions.appInfo(card.packageName)
            },
        )
    }
}

/** The right-hand tile: a preview of four app icons that opens the full app grid. */
@Composable
private fun AllAppsTile(apps: AppGrid?, modifier: Modifier, onClick: () -> Unit) {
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
                    painterResource(R.drawable.ic_apps),
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Spacer(Modifier.height(10.dp))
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

private val TILE_SPACING = 12.dp
private val MIN_TILE_WIDTH = 132.dp
private val PANEL_BOTTOM = 16.dp

/** One row of 180dp tiles plus the handle and the bottom margin. */
private val COLLAPSED_HEIGHT = 180.dp + 20.dp + PANEL_BOTTOM

private val DESATURATE = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/** From this width on (tablets) the dock floats with margins instead of spanning the screen. */
private val FLOATING_MIN_WIDTH = 600.dp
private val MAX_PANEL_WIDTH = 1280.dp
private const val EXIT_MS = 200
