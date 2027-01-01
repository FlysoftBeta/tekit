package app.tekit.dock

import android.graphics.PixelFormat
import android.graphics.Point
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.tekit.R
import app.tekit.TekitAccessibilityService
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
import app.tekit.ui.TekitIcons
import app.tekit.ui.TekitTheme
import kotlin.math.roundToInt

/** Separate windows keep the drag preview out of the application's crop and input region. */
internal class FloatingOverlay(private val service: TekitAccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val panels = mutableSetOf<Panel>()
    private var previewPanel: Panel? = null
    var preview by mutableStateOf<Preview?>(null)
        private set

    data class Preview(
        val bounds: FloatingBounds,
        val image: ImageBitmap?,
        val label: String,
        val shield: Boolean = false,
        val split: DockSplitSide? = null,
    )

    fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).roundToInt()

    @Suppress("DEPRECATION")
    fun display(): FloatingBounds {
        val size = Point().also(wm.defaultDisplay::getRealSize)
        return FloatingBounds(0, 0, size.x, size.y)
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
        return FloatingBounds(
            insets?.stableInsetLeft ?: 0,
            insets?.stableInsetTop ?: systemDimension("status_bar_height"),
            frame.right - (insets?.stableInsetRight ?: 0),
            frame.bottom - (insets?.stableInsetBottom ?: systemDimension("navigation_bar_height")),
        ).fitInside(frame)
    }

    fun showPreview(value: Preview) {
        preview = value
        if (previewPanel != null) return
        previewPanel = add(display(), "Tekit floating preview", touchable = false) {
            preview?.let { FloatingPreview(it) }
        }
    }

    fun hidePreview() {
        remove(previewPanel)
        previewPanel = null
        preview = null
    }

    fun add(bounds: FloatingBounds, title: String, touchable: Boolean = true, content: @Composable () -> Unit): Panel {
        val owner = OverlayOwner()
        val view = ComposeView(service).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent { TekitTheme(content) }
        }
        val params = WindowManager.LayoutParams(
            bounds.width, bounds.height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = bounds.left
            y = bounds.top
            setTitle(title)
        }
        val panel = Panel(view, params, owner)
        try {
            wm.addView(view, params)
            panels += panel
        } catch (failure: RuntimeException) {
            owner.destroy()
            throw failure
        }
        return panel
    }

    fun move(panel: Panel, bounds: FloatingBounds) {
        if (panel !in panels) return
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

    class Panel internal constructor(val view: ComposeView, val params: WindowManager.LayoutParams, val owner: OverlayOwner)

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
    val start: (Offset) -> Unit,
    val move: (Offset) -> Unit,
    val finish: (Offset) -> Unit,
    val cancel: () -> Unit,
)

@Composable
private fun Modifier.floatingDrag(drag: FloatingDrag): Modifier {
    val callbacks by rememberUpdatedState(drag)
    return pointerInput(Unit) {
        val velocity = VelocityTracker()
        detectDragGestures(
            onDragStart = { position -> velocity.resetTracking(); callbacks.start(position) },
            onDragEnd = {
                val value = velocity.calculateVelocity()
                callbacks.finish(Offset(value.x, value.y))
            },
            onDragCancel = { callbacks.cancel() },
        ) { change, amount ->
            velocity.addPosition(change.uptimeMillis, change.position)
            callbacks.move(amount)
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
                modifier = Modifier.weight(1f).floatingDrag(move).padding(horizontal = 6.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(TekitIcons.Drag, stringResource(R.string.floating_move), Modifier.size(18.dp))
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            }
            Control(TekitIcons.Floating, R.string.floating_compact, actions.compact)
            Control(TekitIcons.Remove, R.string.floating_minimize, actions.minimize)
            Control(TekitIcons.SplitWindow, R.string.dock_split, actions.split)
            Control(TekitIcons.OpenExternal, R.string.floating_fullscreen, actions.fullscreen)
        }
    }
}

internal data class FloatingActions(
    val compact: () -> Unit,
    val minimize: () -> Unit,
    val split: () -> Unit,
    val fullscreen: () -> Unit,
)

@Composable
private fun Control(icon: ImageVector, label: Int, action: () -> Unit) {
    FilledTonalIconButton(onClick = action, modifier = Modifier.size(36.dp)) {
        Icon(icon, stringResource(label), Modifier.size(19.dp))
    }
}

@Composable
internal fun FloatingGrip(resize: FloatingDrag) {
    Surface(
        modifier = Modifier.fillMaxSize().floatingDrag(resize),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        tonalElevation = 4.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(TekitIcons.Density, stringResource(R.string.floating_resize), Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun FloatingCompact(
    label: String,
    image: ImageBitmap?,
    appIcon: ImageBitmap?,
    edge: Boolean,
    restore: () -> Unit,
    drag: FloatingDrag,
) {
    Surface(
        onClick = restore,
        modifier = Modifier.fillMaxSize().then(if (edge) Modifier else Modifier.floatingDrag(drag)),
        shape = RoundedCornerShape(if (edge) 14.dp else 18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 5.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (!edge && image != null) {
                Image(image, label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else if (appIcon != null) {
                Image(appIcon, label, Modifier.size(if (edge) 22.dp else 38.dp))
            } else {
                Icon(TekitIcons.Floating, label, Modifier.size(22.dp))
            }
            if (!edge) {
                Surface(
                    modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
                    shape = RoundedCornerShape(9.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun FloatingPreview(preview: FloatingOverlay.Preview) {
    val bounds = preview.bounds
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize().then(if (preview.shield) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier)) {
        Surface(
            modifier = Modifier.offset { IntOffset(bounds.left, bounds.top) }
                .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
                .border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp)),
            shape = RoundedCornerShape(12.dp),
            color = if (preview.shield || preview.image != null) MaterialTheme.colorScheme.surfaceContainerHigh
                else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.15f),
        ) {
            Box(Modifier.fillMaxSize()) {
                preview.image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (preview.split != null) {
                    Surface(Modifier.align(Alignment.Center), shape = RoundedCornerShape(14.dp)) {
                        Text(stringResource(R.string.dock_split), Modifier.padding(12.dp))
                    }
                } else if (preview.shield && preview.image == null) {
                    Text(preview.label, Modifier.align(Alignment.Center), style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}
