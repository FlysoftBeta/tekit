package app.tekit.dock

import android.graphics.PixelFormat
import android.graphics.Point
import android.os.IBinder
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.tekit.R
import app.tekit.TekitAccessibilityService
import app.tekit.protocol.FloatingBounds
import app.tekit.ui.TekitIcons
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

private val FloatingWindowRadius = 14.dp
internal val FloatingWindowShape = RoundedCornerShape(FloatingWindowRadius)

internal data class FloatingHandoff(val backdrop: ImageBitmap?)

internal enum class FloatingTouch { PASS, HANDLE, INTERCEPT }

/** Separate windows keep the drag preview out of the application's crop and input region. */
internal class FloatingOverlay(private val service: TekitAccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val panels = mutableSetOf<Panel>()
    private var previewPanel: Panel? = null
    private var handoffViewport by mutableStateOf(display())
    var handoffViewportChangedAt = 0L
        private set
    var preview by mutableStateOf<Preview?>(null)
        private set

    data class Preview(
        val target: FloatingDrop? = null,
        val targetBounds: FloatingBounds? = null,
        val targetProgress: Float = 1f,
        val splitStrips: List<FloatingBounds> = emptyList(),
    )

    data class Frame(val bounds: FloatingBounds, val visible: List<FloatingBounds>, val shadow: Boolean)

    fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).roundToInt()

    fun captionHeight(): Int = dp(32) + 2 * dp(5)

    fun shadowPadding(): Int = dp(20)

    @Suppress("DEPRECATION")
    fun display(): FloatingBounds {
        val size = Point().also(wm.defaultDisplay::getRealSize)
        return FloatingBounds(0, 0, size.x, size.y)
    }

    @Suppress("DEPRECATION")
    fun naturalLandscape(): Boolean {
        val bounds = display()
        val rotation = wm.defaultDisplay.rotation
        val transposed = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        return if (transposed) bounds.height > bounds.width else bounds.width > bounds.height
    }

    @Suppress("DEPRECATION")
    fun workArea(): FloatingBounds {
        val frame = display()
        val insets = previewPanel?.view?.rootWindowInsets
        val resources = service.resources
        fun systemDimension(name: String): Int {
            val id = resources.getIdentifier(name, "dimen", "android")
            return if (id == 0) 0 else resources.getDimensionPixelSize(id)
        }
        val left = insets?.stableInsetLeft ?: 0
        val right = insets?.stableInsetRight ?: 0
        val status = maxOf(insets?.stableInsetTop ?: 0, systemDimension("status_bar_height"))
        val navigation = if (left > 0 || right > 0) 0 else systemDimension("navigation_bar_height")
        return FloatingBounds(
            left,
            status,
            frame.right - right,
            frame.bottom - maxOf(insets?.stableInsetBottom ?: 0, navigation),
        ).fitInside(frame)
    }

    fun showPreview(value: Preview) {
        preview = value
        if (previewPanel != null) return
        previewPanel = add(display(), "Tekit floating preview", touchable = false) {
            FloatingPreview { preview }
        }
    }

    fun hidePreview() {
        remove(previewPanel)
        previewPanel = null
        preview = null
    }

    fun primaryDisplayChanged() {
        val bounds = display()
        if (handoffViewport != bounds) {
            handoffViewport = bounds
            handoffViewportChangedAt = SystemClock.uptimeMillis()
        }
    }

    fun showHandoff(handoff: FloatingHandoff, contentScale: ContentScale = ContentScale.Crop): Panel {
        primaryDisplayChanged()
        // Keep the same buffer across a quarter-turn so either viewport is covered before relayout.
        val side = maxOf(handoffViewport.width, handoffViewport.height)
        return add(
            FloatingBounds(0, 0, side, side), "Tekit floating handoff",
            touchable = false, layoutBeyondDisplay = true,
        ) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                handoff.backdrop?.let { image ->
                    val viewport = handoffViewport
                    val size = with(LocalDensity.current) { Modifier.size(viewport.width.toDp(), viewport.height.toDp()) }
                    Image(image, null, size, contentScale = contentScale)
                }
            }
        }
    }

    fun add(bounds: FloatingBounds, title: String, touchable: Boolean = true,
            tapRegion: ((IBinder, IBinder, android.graphics.Rect) -> Boolean)? = null,
            clipTouch: Boolean = tapRegion != null,
            layoutBeyondDisplay: Boolean = false,
            onTouch: ((MotionEvent) -> FloatingTouch)? = null,
            content: @Composable () -> Unit): Panel {
        val owner = OverlayOwner()
        val compose = ComposeView(service).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent { TekitTheme(content) }
        }
        val view = if (onTouch == null) compose else object : FrameLayout(service) {
            init {
                addView(compose, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }

            override fun dispatchTouchEvent(event: MotionEvent): Boolean = when (onTouch(event)) {
                FloatingTouch.PASS -> super.dispatchTouchEvent(event)
                FloatingTouch.HANDLE -> true
                FloatingTouch.INTERCEPT -> {
                    val cancel = MotionEvent.obtain(event)
                    try {
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                    } finally {
                        cancel.recycle()
                    }
                    true
                }
            }
        }
        view.setViewTreeLifecycleOwner(owner)
        view.setViewTreeSavedStateRegistryOwner(owner)
        val params = WindowManager.LayoutParams(
            bounds.width, bounds.height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = bounds.left
            y = bounds.top
            if (layoutBeyondDisplay) flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            setTitle(title)
        }
        val touch = if (clipTouch) PieTouchableRegion.attach(view, bounds) else null
        val panel = Panel(view, params, owner, tapRegion?.let { PieTapExclusion(view, it, touch?.localBounds) }, touch)
        try {
            wm.addView(view, params)
            panels += panel
        } catch (failure: RuntimeException) {
            owner.destroy()
            throw failure
        }
        return panel
    }

    fun move(
        panel: Panel, bounds: FloatingBounds, touchBounds: FloatingBounds = bounds,
        touchExtras: List<FloatingBounds> = emptyList(),
    ) {
        if (panel !in panels) return
        panel.touchRegion?.update(touchBounds.offsetBy(-bounds.left, -bounds.top),
            touchExtras.map { it.offsetBy(-bounds.left, -bounds.top) })
        panel.params.apply {
            if (x == bounds.left && y == bounds.top && width == bounds.width && height == bounds.height) return
            x = bounds.left
            y = bounds.top
            width = bounds.width
            height = bounds.height
        }
        wm.updateViewLayout(panel.view, panel.params)
    }

    fun remove(panel: Panel?) {
        if (panel == null || !panels.remove(panel)) return
        try {
            panel.tapExclusion?.close()
            panel.touchRegion?.close()
            wm.removeViewImmediate(panel.view)
        } finally {
            panel.owner.destroy()
        }
    }

    fun close() {
        panels.toList().forEach(::remove)
        previewPanel = null
        preview = null
    }

    class Panel internal constructor(val view: View, val params: WindowManager.LayoutParams,
                                     val owner: OverlayOwner, val tapExclusion: PieTapExclusion?,
                                     val touchRegion: PieTouchableRegion?) {
        suspend fun awaitPreDraw() = suspendCancellableCoroutine<Unit> { continuation ->
            val listener = view.doOnPreDraw { continuation.resume(Unit) }
            continuation.invokeOnCancellation { listener.removeListener() }
        }
    }

    class OverlayOwner : SavedStateRegistryOwner, LifecycleOwner {
        private val events = LifecycleRegistry(this)
        private val savedState = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = events
        override val savedStateRegistry get() = savedState.savedStateRegistry

        init {
            savedState.performAttach()
            savedState.performRestore(null)
            events.currentState = Lifecycle.State.RESUMED
        }

        fun destroy() { events.currentState = Lifecycle.State.DESTROYED }
    }
}

internal class FloatingDrag(
    val start: (Offset) -> Boolean,
    val move: (Offset, Offset) -> Unit,
    val finish: (Offset) -> Unit,
    val cancel: () -> Unit,
)

@Composable
private fun Modifier.floatingDrag(drag: FloatingDrag, horizontalOnly: Boolean = false): Modifier {
    val callbacks by rememberUpdatedState(drag)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return onGloballyPositioned { coordinates = it }.pointerInput(horizontalOnly) {
        fun screenPosition(position: Offset): Offset? =
            coordinates?.takeIf { it.isAttached }?.localToScreen(position)
                ?.takeIf { it.x.isFinite() && it.y.isFinite() }

        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val downOnScreen = screenPosition(down.position) ?: return@awaitEachGesture
            var accepted = false
            fun acceptDrag(change: PointerInputChange) {
                accepted = screenPosition(change.position) != null && callbacks.start(downOnScreen)
                if (accepted) change.consume()
            }
            val start = (if (horizontalOnly) {
                awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> acceptDrag(change) }
            } else {
                awaitTouchSlopOrCancellation(down.id) { change, _ -> acceptDrag(change) }
            }) ?: return@awaitEachGesture
            if (!accepted) return@awaitEachGesture
            val velocity = VelocityTracker()
            velocity.addPosition(down.uptimeMillis, downOnScreen)
            var finished = false
            try {
                val startOnScreen = screenPosition(start.position) ?: return@awaitEachGesture
                velocity.addPosition(start.uptimeMillis, startOnScreen)
                var lastOnScreen = startOnScreen
                var lastMovementAt = start.uptimeMillis
                var movementVelocity = Offset.Zero
                callbacks.move(startOnScreen, Offset.Zero)
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    val onScreen = screenPosition(change.position) ?: break
                    change.consume()
                    if (onScreen != lastOnScreen) {
                        velocity.addPosition(change.uptimeMillis, onScreen)
                        val sample = velocity.calculateVelocity()
                        movementVelocity = Offset(sample.x, sample.y)
                        val duration = change.uptimeMillis - down.uptimeMillis
                        if (duration in 1L..220L) {
                            val average = (onScreen - downOnScreen) * (1000f / duration)
                            val aligned = average.x * movementVelocity.x + average.y * movementVelocity.y >= 0f
                            if (aligned && average.getDistanceSquared() > movementVelocity.getDistanceSquared()) {
                                movementVelocity = average
                            }
                        }
                        callbacks.move(onScreen, movementVelocity)
                        lastOnScreen = onScreen
                        lastMovementAt = change.uptimeMillis
                    }
                    if (!change.pressed) {
                        finished = true
                        callbacks.finish(if (change.uptimeMillis - lastMovementAt <= 80L) movementVelocity else Offset.Zero)
                        break
                    }
                }
            } finally {
                if (!finished) callbacks.cancel()
            }
        }
    }
}

@Composable
internal fun FloatingCaption(label: String, move: FloatingDrag, actions: FloatingActions) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).fillMaxHeight().floatingDrag(move).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(TekitIcons.Drag, stringResource(R.string.floating_move), Modifier.size(18.dp))
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            }
            actions.freeResize()?.let { enabled ->
                FilledTonalIconToggleButton(enabled, actions.setFreeResize, Modifier.size(36.dp)) {
                    Icon(TekitIcons.Density, stringResource(R.string.floating_free_resize), Modifier.size(19.dp))
                }
            }
            Control(TekitIcons.MaximizeWindow, R.string.floating_maximize, actions.maximize)
            Control(TekitIcons.Remove, R.string.floating_minimize, actions.minimize)
            Control(TekitIcons.Close, R.string.floating_close, actions.close)
        }
    }
}

internal data class FloatingActions(
    val maximize: () -> Unit,
    val minimize: () -> Unit,
    val close: () -> Unit,
    val freeResize: () -> Boolean?,
    val setFreeResize: (Boolean) -> Unit,
)

@Composable
private fun Control(icon: ImageVector, label: Int, action: () -> Unit) {
    FilledTonalIconButton(onClick = action, modifier = Modifier.size(36.dp)) {
        Icon(icon, stringResource(label), Modifier.size(19.dp))
    }
}

internal data class FloatingEdgeItem(val id: Int, val label: String, val icon: ImageBitmap?, val seed: Int?, val open: () -> Unit)

internal const val EDGE_TAB_SIZE_DP = 56
internal const val EDGE_SHADOW_DP = 14

@Composable
internal fun FloatingEdgeShelf(edge: FloatingEdge, items: List<FloatingEdgeItem>, scroll: Boolean, shadow: Boolean,
                              drag: FloatingDrag) {
    val left = edge == FloatingEdge.LEFT
    val radius = 14.dp
    val shape = if (left) AbsoluteRoundedCornerShape(topRight = radius, bottomRight = radius)
        else AbsoluteRoundedCornerShape(topLeft = radius, bottomLeft = radius)
    val margin = if (shadow) EDGE_SHADOW_DP.dp else 0.dp
    val tint = items.singleOrNull()?.seed?.let { TileColor.colors(it, isSystemInDarkTheme()) }
    val viewport = Modifier.fillMaxSize().absolutePadding(left = if (left) 0.dp else margin, top = margin,
        right = if (left) margin else 0.dp, bottom = margin)
    val scrollModifier = if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Surface(
        modifier = viewport.then(if (shadow) Modifier.shadow(8.dp, shape, clip = false) else Modifier),
        shape = shape,
        color = tint?.container ?: MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = tint?.content ?: MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.floatingDrag(drag, horizontalOnly = scroll).then(scrollModifier),
            horizontalAlignment = Alignment.CenterHorizontally) {
            items.forEach { item ->
                key(item.id) {
                    Surface(onClick = item.open, modifier = Modifier.size(EDGE_TAB_SIZE_DP.dp), color = Color.Transparent) {
                        Box(contentAlignment = Alignment.Center) {
                            val icon = item.icon
                            if (icon != null) Image(icon, item.label, Modifier.size(32.dp))
                            else Icon(TekitIcons.Floating, item.label, Modifier.size(26.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FloatingFrame(frame: () -> FloatingOverlay.Frame?) {
    val view = LocalView.current
    val screen = remember { IntArray(2) }
    val shadowPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
    val border = MaterialTheme.colorScheme.outline
    Canvas(Modifier.fillMaxSize()) {
        val state = frame() ?: return@Canvas
        view.getLocationOnScreen(screen)
        val x = -screen[0]
        val y = -screen[1]
        val bounds = state.bounds.offsetBy(x, y)
        val left = bounds.left.toFloat()
        val top = bounds.top.toFloat()
        val right = bounds.right.toFloat()
        val bottom = bounds.bottom.toFloat()
        val radius = FloatingWindowRadius.toPx()
        val outline = Path().apply {
            addRoundRect(RoundRect(Rect(left, top, right, bottom), CornerRadius(radius)))
        }
        val visible = Path().apply {
            state.visible.forEach { rect ->
                addRect(Rect((rect.left + x).toFloat(), (rect.top + y).toFloat(),
                    (rect.right + x).toFloat(), (rect.bottom + y).toFloat()))
            }
        }
        clipPath(visible) {
            if (state.shadow) {
                drawFloatingShadow(Rect(left, top, right, bottom), radius, outline, shadowPaint)
            }
            val stroke = 1.dp.toPx()
            val inset = stroke / 2
            if (bounds.width > stroke && bounds.height > stroke) {
                drawRoundRect(border, Offset(left + inset, top + inset),
                    Size(bounds.width - stroke, bounds.height - stroke),
                    CornerRadius((radius - inset).coerceAtLeast(0f)), style = Stroke(stroke))
            }
        }
    }
}

internal fun Modifier.floatingShadow(padding: Int, visible: () -> Boolean): Modifier = drawWithCache {
    val inset = padding.toFloat()
    val bounds = Rect(inset, inset, size.width - inset, size.height - inset)
    val radius = FloatingWindowRadius.toPx()
    val outline = Path().apply { addRoundRect(RoundRect(bounds, CornerRadius(radius))) }
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    onDrawBehind {
        if (visible()) drawFloatingShadow(bounds, radius, outline, paint)
    }
}

private fun DrawScope.drawFloatingShadow(bounds: Rect, radius: Float, outline: Path, paint: android.graphics.Paint) {
    clipPath(outline, ClipOp.Difference) {
        paint.setShadowLayer(10.dp.toPx(), 0f, 0f, 0x70000000)
        drawIntoCanvas {
            it.nativeCanvas.drawRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom, radius, radius, paint)
        }
    }
}

@Composable
private fun FloatingPreview(preview: () -> FloatingOverlay.Preview?) {
    val colors = MaterialTheme.colorScheme
    val view = LocalView.current
    val viewPosition = remember { IntArray(2) }
    Canvas(Modifier.fillMaxSize()) {
        val frame = preview() ?: return@Canvas
        view.getLocationOnScreen(viewPosition)
        val x = -viewPosition[0]
        val y = -viewPosition[1]
        frame.splitStrips.forEachIndexed { index, bounds ->
            val strip = bounds.offsetBy(x, y)
            val target = if (index == 0) FloatingDrop.SPLIT_START else FloatingDrop.SPLIT_END
            val selected = frame.target == target
            val alpha = if (selected) 0.44f + 0.4f * frame.targetProgress else 0.28f
            val thickness = (if (selected) 5.dp else 3.dp).toPx()
            val inset = 5.dp.toPx()
            val left = if (index == 0) strip.left + inset else strip.right - inset - thickness
            drawRoundRect(colors.primary.copy(alpha = alpha), Offset(left, strip.top.toFloat()),
                Size(thickness, strip.height.toFloat()), CornerRadius(thickness / 2))
        }
        frame.targetBounds?.offsetBy(x, y)?.let { target ->
            drawRoundRect(
                colors.primary.copy(alpha = 0.05f + 0.14f * frame.targetProgress),
                Offset(target.left.toFloat(), target.top.toFloat()),
                Size(target.width.toFloat(), target.height.toFloat()),
                CornerRadius(16.dp.toPx()),
            )
        }
    }
}
