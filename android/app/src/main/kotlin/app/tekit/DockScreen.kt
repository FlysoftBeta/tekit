package app.tekit

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The dock: a panel over the current app. Collapsed it takes 60% of the height with the recent cards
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
    val sheetFraction by animateFloatAsState(
        if (expanded) 1f else COLLAPSED_FRACTION,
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
                        .height(maxHeight * sheetFraction),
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
                                onLaunch = actions::launch,
                            )
                        } else {
                            RecentPanel(
                                state = state,
                                actions = actions,
                                tileWidth = if (floating) 120.dp else 96.dp,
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
    fun appInfo(card: DockCard)
    /** Closes every task; recent cards stay. */
    fun closeAll()
    fun launch(app: LauncherApp)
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
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.dock_recent_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (cards.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    pluralStringResource(R.plurals.dock_task_count, cards.size, cards.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = actions::closeAll, enabled = cards.any { it.state is DockCardState.Task }) {
                Text(stringResource(R.string.dock_close_all))
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(bottom = 16.dp),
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
                        TaskRow(tasks.cards, state.icons, state.thumbnails, actions)
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            AllAppsTile(state.apps, width = tileWidth, onClick = onAllApps)
        }
    }
}

@Composable
private fun TaskRow(
    cards: List<DockCard>,
    icons: Map<String, ImageBitmap?>,
    thumbnails: Map<String, ImageBitmap>,
    actions: DockActions,
) {
    val now = remember(cards) { System.currentTimeMillis() }
    val configuration = LocalConfiguration.current
    val screenAspect = configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.coerceAtLeast(1)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The thumbnail area keeps the screen's shape, so snapshots fill it without letterboxing.
        val thumbnailHeight = maxHeight - CARD_CHROME_HEIGHT
        val cardWidth = (thumbnailHeight * screenAspect + CARD_PADDING * 2)
            .coerceIn(MIN_CARD_WIDTH, maxOf(MIN_CARD_WIDTH, maxWidth * 0.9f))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(CARD_SPACING),
            contentPadding = PaddingValues(end = 4.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(cards, key = { it.key }) { card ->
                TaskCard(
                    card = card,
                    icon = icons[iconKey(card)],
                    thumbnail = thumbnails[card.key],
                    elapsed = Elapsed.between(now, card.lastActiveAt),
                    actions = actions,
                    modifier = Modifier
                        .width(cardWidth)
                        .animateItem(),
                )
            }
        }
    }
}

/**
 * A card: tap opens it, the close button or an upward swipe closes it, a long press offers the
 * rest. A recent card (no task) shows its kept screen desaturated.
 */
@Composable
private fun TaskCard(
    card: DockCard,
    icon: ImageBitmap?,
    thumbnail: ImageBitmap?,
    elapsed: Elapsed,
    actions: DockActions,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    var menu by remember { mutableStateOf(false) }
    val dismissDistance = with(LocalDensity.current) { 96.dp.toPx() }
    val accent = if (card.color != 0) Color(card.color) else MaterialTheme.colorScheme.primary
    val task = card.state as? DockCardState.Task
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
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .combinedClickable(onClick = { actions.open(card) }, onLongClick = { menu = true })
                .padding(CARD_PADDING),
        ) {
            Row(
                Modifier.height(CARD_HEADER_HEIGHT),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(icon, card.title, size = 28)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        card.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    card.subtitle?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box {
                    IconButton(onClick = { actions.close(card) }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(
                                if (task != null) R.string.dock_close_task else R.string.dock_forget,
                            ),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    CardMenu(card, expanded = menu, actions = actions, onDismiss = { menu = false })
                }
            }
            Thumbnail(
                card = card,
                icon = icon,
                thumbnail = thumbnail.takeUnless { task?.current == true },
                accent = accent,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
            Row(
                Modifier.height(CARD_FOOTER_HEIGHT),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (task?.running == true) accent else MaterialTheme.colorScheme.outline),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        task == null -> stringResource(R.string.dock_not_running, elapsedText(elapsed))
                        task.current -> stringResource(R.string.dock_current)
                        else -> elapsedText(elapsed)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The card body: the task's snapshot, or the app icon on its accent when there is none (the
 * current task's screen is right behind the dock, so it never gets one).
 */
@Composable
private fun Thumbnail(
    card: DockCard,
    icon: ImageBitmap?,
    thumbnail: ImageBitmap?,
    accent: Color,
    modifier: Modifier,
) {
    val recent = card.state is DockCardState.Recent
    Box(
        modifier
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
                Brush.verticalGradient(listOf(accent.copy(alpha = 0.28f), accent.copy(alpha = 0.10f))),
            ),
        contentAlignment = Alignment.Center,
    ) {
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
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(Modifier.graphicsLayer { alpha = if (recent) 0.6f else 1f }) {
                        AppIcon(icon, card.title, size = 56)
                    }
                }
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
                actions.appInfo(card)
            },
        )
    }
}

/** The right-hand tile: a preview of four app icons that opens the full app grid. */
@Composable
private fun AllAppsTile(apps: List<LauncherApp>?, width: Dp, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .width(width)
            .fillMaxHeight(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val preview = apps.orEmpty().filterNot { it.own }.take(4)
            if (preview.size == 4) {
                for (row in preview.chunked(2)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (app in row) AppIcon(app.icon, app.label, size = 28)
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

private val CARD_SPACING = 12.dp
private val CARD_PADDING = 10.dp
private val CARD_HEADER_HEIGHT = 40.dp
private val CARD_FOOTER_HEIGHT = 24.dp
private val MIN_CARD_WIDTH = 160.dp

/** Card height outside the thumbnail: padding, header, footer and the thumbnail's own margin. */
private val CARD_CHROME_HEIGHT = CARD_PADDING * 2 + CARD_HEADER_HEIGHT + CARD_FOOTER_HEIGHT + 8.dp

private val DESATURATE = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/** From this width on (tablets) the dock floats with margins instead of spanning the screen. */
private val FLOATING_MIN_WIDTH = 600.dp
private val MAX_PANEL_WIDTH = 1280.dp
private const val COLLAPSED_FRACTION = 0.6f
private const val EXIT_MS = 200
