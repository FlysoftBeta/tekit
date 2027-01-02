package app.tekit.dock

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Binder
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.tekit.DaemonClient
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FloatingDisplayProjection
import app.tekit.protocol.LiveFloatOpen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/** A task keeps its display while the host surface is hidden or replaced. */
internal class LiveFloatingWindow(
    private val overlay: FloatingOverlay,
    private val daemon: DaemonClient,
    private val scope: CoroutineScope,
    private val onOutputConfigured: () -> Unit,
) {
    private data class Output(val surface: Surface, val width: Int, val height: Int, val dpi: Int)

    private class Mount(
        var width: Int,
        var height: Int,
        val shadowInset: Int,
        val onTouchStarted: (Int) -> Unit,
        val onTouchFinished: () -> Unit,
    ) {
        val ready = CompletableDeferred<Output>()
        val firstFrame = CompletableDeferred<Unit>()
        var viewport by mutableStateOf(IntSize.Zero)
        var viewportOffset by mutableStateOf(IntOffset(-shadowInset, -shadowInset))
        var bodyPan by mutableStateOf(0)
        var showShadow by mutableStateOf(false)
        var integratedFrame by mutableStateOf(false)
        var moving by mutableStateOf(false)
        var transitioning by mutableStateOf(false)
        var panel: FloatingOverlay.Panel? = null
        var content: FrameLayout? = null
        var visible: DisplayTexture? = null
        var pending: DisplayTexture? = null
        var resizeRegions = emptyMap<FloatingResizeEdge, FloatingBounds>()
        var touchBounds: FloatingBounds? = null
        var resizeTouch: ResizeTouch? = null
    }

    private class DisplayTexture(context: Context, val bufferWidth: Int, val bufferHeight: Int) : TextureView(context) {
        var producer: Surface? = null
        private var projection: FloatingDisplayProjection? = null
        val logicalWidth get() = projection?.width ?: bufferWidth
        val logicalHeight get() = projection?.height ?: bufferHeight

        fun sizeBuffer(texture: SurfaceTexture) = texture.setDefaultBufferSize(bufferWidth, bufferHeight)

        fun setProjection(value: FloatingDisplayProjection) {
            if (projection == value) return
            projection = value
            requestLayout()
            updateTransform()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val scale = minOf(width.toFloat() / logicalWidth, height.toFloat() / logicalHeight)
            setMeasuredDimension((logicalWidth * scale).roundToInt(), (logicalHeight * scale).roundToInt())
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateTransform()
        }

        private fun updateTransform() {
            if (width == 0 || height == 0) return
            val w = width.toFloat()
            val h = height.toFloat()
            val mapping = when (projection?.rotation) {
                Surface.ROTATION_90 -> floatArrayOf(0f, h, 0f, 0f, w, h)
                Surface.ROTATION_180 -> floatArrayOf(w, h, 0f, h, w, 0f)
                Surface.ROTATION_270 -> floatArrayOf(w, 0f, w, h, 0f, 0f)
                else -> null
            }
            // Undo the compositor's rotation inside the fitted content rectangle.
            val matrix = Matrix()
            if (mapping != null) matrix.setPolyToPoly(floatArrayOf(0f, 0f, w, 0f, 0f, h), 0, mapping, 0, 3)
            setTransform(matrix)
        }
    }

    private class TouchStream(val texture: DisplayTexture, val target: Output,
                              val screenX: Float, val screenY: Float, val scaleX: Float, val scaleY: Float) {
        var lastEvent: MotionEvent? = null
    }

    private class ResizeTouch(
        val pointer: Int, val edge: FloatingResizeEdge, val down: Offset,
        val inside: Boolean, val slop: Int, val drag: FloatingDrag,
    ) {
        var active = false
        val dispatch get() = if (active || !inside) FloatingTouch.HANDLE else FloatingTouch.PASS
    }

    private val owner = Binder()
    private val transport = Mutex()
    private var mount: Mount? = null
    private var output: Output? = null
    private var attached: Output? = null
    private var update: Job? = null
    private var taskId: Int? = null
    private var closing = false
    private var projection: FloatingDisplayProjection? = null
    private var touch: TouchStream? = null
    val view: View? get() = mount?.panel?.view
    val hasIntegratedFrame: Boolean get() = mount?.integratedFrame == true

    fun projection(value: FloatingDisplayProjection): Boolean {
        val target = attached ?: return false
        if (output !== target || target.width != value.bufferWidth || target.height != value.bufferHeight) return false
        if (projection == value) return true
        endTouch(cancel = true)
        projection = value
        mount?.let { current ->
            listOfNotNull(current.visible, current.pending).forEach { texture ->
                if (texture.producer === target.surface) texture.setProjection(value)
            }
        }
        return true
    }

    fun editorBottom(logicalRight: Int, logicalBottom: Int): Int? = mount?.visible?.let { view ->
        if (view.height <= 0 || logicalRight !in 1..view.logicalWidth || logicalBottom !in 1..view.logicalHeight) null
        else view.top + (logicalBottom.toFloat() * view.height / view.logicalHeight).roundToInt()
    }

    fun mount(
        placement: FloatingPlacement,
        bufferSize: IntSize,
        label: String,
        move: FloatingDrag,
        resize: (FloatingResizeEdge) -> FloatingDrag,
        actions: FloatingActions,
        onTouchStarted: (Int) -> Unit,
        onTouchFinished: () -> Unit,
    ) {
        if (mount != null) {
            move(placement, bufferSize)
            return
        }
        val newMount = Mount(bufferSize.width, bufferSize.height, overlay.shadowPadding(),
            onTouchStarted, onTouchFinished)
        newMount.viewport = IntSize(placement.viewport.width, placement.viewport.height)
        newMount.bodyPan = placement.bodyPan
        mount = newMount
        try {
            newMount.panel = overlay.add(placement.window, "Tekit floating application", tapRegion = { session, window, region ->
                taskId != null && daemon.updateFloatingTapRegion(owner, session, window,
                    region.left, region.top, region.width(), region.height())
            }, onTouch = { handleResizeTouch(newMount, it, resize) }) {
                Box(Modifier.fillMaxSize().clipToBounds()) {
                    val density = LocalDensity.current
                    val viewport = newMount.viewport
                    val padding = newMount.shadowInset
                    val caption = with(density) { overlay.captionHeight().toDp() }
                    val inset = with(density) { padding.toDp() }
                    val size = with(density) {
                        Modifier.graphicsLayer {
                            translationX = newMount.viewportOffset.x.toFloat()
                            translationY = newMount.viewportOffset.y.toFloat()
                        }
                            .wrapContentSize(Alignment.TopStart, unbounded = true)
                            .size((viewport.width + padding * 2).toDp(), (viewport.height + padding * 2).toDp())
                    }
                    val shadow = Modifier.floatingShadow(padding) { newMount.showShadow }
                    val frame = if (newMount.integratedFrame || newMount.moving || newMount.transitioning) {
                        Modifier.border(1.dp, MaterialTheme.colorScheme.outline, FloatingWindowShape)
                    } else Modifier
                    Column(size.then(shadow).padding(inset).clip(FloatingWindowShape).then(frame)) {
                        Box(Modifier.fillMaxWidth().height(caption)) { FloatingCaption(label, move, actions) }
                        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize().offset { IntOffset(0, -newMount.bodyPan) },
                                factory = { context ->
                                    FrameLayout(context).also { content ->
                                        newMount.content = content
                                        prepareTexture(newMount, content)
                                    }
                                },
                            )
                        }
                    }
                }
            }
            newMount.integratedFrame = newMount.panel?.touchRegion != null
            move(placement, bufferSize)
        } catch (failure: Exception) {
            mount = null
            throw failure
        }
    }

    suspend fun open(app: DockSplitApp): Int {
        val current = checkNotNull(mount)
        val ready = withTimeout(3_000) { current.ready.await() }
        try {
            return transport.withLock {
                check(mount === current && ready.surface.isValid)
                val result = daemon.openFloatingDisplay(LiveFloatOpen(app.taskId, ready.width, ready.height, ready.dpi,
                    app.packageName), ready.surface, owner)
                taskId = result
                attached = ready
                scheduleOutput()
                result
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) { runCatching { daemon.closeLiveFloat(owner) } }
            throw failure
        }
    }

    suspend fun awaitFirstFrame(timeoutMillis: Long) {
        val current = mount ?: return
        withTimeoutOrNull(timeoutMillis) { current.firstFrame.await() }
    }

    fun captureFrame(): ImageBitmap? {
        val texture = mount?.visible?.takeIf { it.isAvailable && it.width > 0 && it.height > 0 } ?: return null
        val scale = minOf(1f, PREVIEW_MAX_SIDE.toFloat() / maxOf(texture.width, texture.height))
        return texture.getBitmap(
            (texture.width * scale).roundToInt().coerceAtLeast(1),
            (texture.height * scale).roundToInt().coerceAtLeast(1),
        )?.asImageBitmap()
    }

    fun setVisible(visible: Boolean) {
        val current = mount ?: return
        val panel = current.panel ?: return
        val wasVisible = panel.view.visibility == View.VISIBLE
        panel.view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (!visible && wasVisible) {
            cancelResize(current)
            endTouch(cancel = true)
            panel.tapExclusion?.clear()
        }
    }

    fun move(placement: FloatingPlacement, bufferSize: IntSize) {
        val current = mount ?: return
        current.moving = false
        current.transitioning = false
        val area = overlay.workArea()
        current.resizeRegions = placement.resizeRegions(area, overlay.captionHeight(), overlay.dp(8), overlay.dp(16))
        current.touchBounds = placement.window
        val extra = if (current.integratedFrame) current.resizeRegions.values.toList() else emptyList()
        val padded = placement.viewport.outset(current.shadowInset)
        val shadow = current.integratedFrame && placement.exposed && area.contains(padded)
        val scene = when {
            !shadow -> placement.window
            placement.visibleBottom < placement.viewport.bottom -> padded.copy(bottom = placement.visibleBottom)
            else -> padded
        }
        val inputScene = extra.fold(scene) { bounds, region ->
            FloatingBounds(minOf(bounds.left, region.left), minOf(bounds.top, region.top),
                maxOf(bounds.right, region.right), maxOf(bounds.bottom, region.bottom))
        }
        placeViewport(current, placement, inputScene, shadow, placement.window, extra)
        if (current.width != bufferSize.width || current.height != bufferSize.height) {
            current.width = bufferSize.width
            current.height = bufferSize.height
            current.content?.let { prepareTexture(current, it) }
        }
    }

    fun previewMove(placement: FloatingPlacement, scene: FloatingBounds) {
        val current = mount ?: return
        if (!current.moving) {
            endTouch(cancel = true)
            current.moving = true
        }
        val shadow = scene.contains(placement.viewport.outset(current.shadowInset))
        placeViewport(current, placement, scene, shadow)
    }

    fun previewResize(placement: FloatingPlacement, space: FloatingBounds) {
        val current = mount ?: return
        // Reserve room for the gesture while the TextureView scales within the same host window.
        val padded = placement.viewport.outset(if (current.integratedFrame) current.shadowInset else 0)
        val scene = FloatingBounds(maxOf(padded.left, space.left), maxOf(padded.top, space.top), space.right, space.bottom)
        placeViewport(current, placement, scene, current.integratedFrame && scene.contains(padded))
    }

    fun previewTransition(bounds: FloatingBounds, scene: FloatingBounds) {
        val current = mount ?: return
        if (!current.transitioning) {
            endTouch(cancel = true)
            current.transitioning = true
        }
        current.moving = false
        placeViewport(current, FloatingPlacement(bounds, bounds.bottom, 0), scene, shadow = false)
    }

    private fun placeViewport(current: Mount, placement: FloatingPlacement, scene: FloatingBounds, shadow: Boolean,
                              touchBounds: FloatingBounds = scene, touchExtras: List<FloatingBounds> = emptyList()) {
        val panel = current.panel ?: return
        // Pie may present a buffered frame at the new surface position during resize.
        val host = if (current.integratedFrame) scene.copy(left = 0, top = 0) else scene
        // The content inset stays fixed as the shadow enters or leaves the drawable area.
        val pad = current.shadowInset
        val bounds = placement.viewport
        current.bodyPan = placement.bodyPan
        current.showShadow = shadow
        current.viewportOffset = IntOffset(bounds.left - host.left - pad, bounds.top - host.top - pad)
        current.viewport = IntSize(bounds.width, bounds.height)
        overlay.move(panel, host, touchBounds, touchExtras)
    }

    private fun handleResizeTouch(
        current: Mount, event: MotionEvent, resize: (FloatingResizeEdge) -> FloatingDrag,
    ): FloatingTouch {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            cancelResize(current)
            if (mount !== current || closing || current.moving || current.transitioning || taskId == null) return FloatingTouch.PASS
            val down = Offset(event.rawX, event.rawY)
            val edge = current.resizeRegions.entries.firstOrNull { it.value.contains(down) }?.key ?: return FloatingTouch.PASS
            val panel = current.panel ?: return FloatingTouch.PASS
            val inside = current.touchBounds?.contains(down) == true
            val slop = ViewConfiguration.get(panel.view.context).scaledTouchSlop
            return ResizeTouch(event.getPointerId(0), edge, down, inside, slop, resize(edge))
                .also { current.resizeTouch = it }.dispatch
        }
        val touch = current.resizeTouch ?: return FloatingTouch.PASS
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN && !touch.active) {
            cancelResize(current)
            return touch.dispatch
        }
        val index = event.findPointerIndex(touch.pointer)
        if (index < 0) {
            cancelResize(current)
            return touch.dispatch
        }
        val point = Offset(event.rawX + event.getX(index) - event.x, event.rawY + event.getY(index) - event.y)
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP && index == event.actionIndex) {
            current.resizeTouch = null
            if (touch.active) {
                touch.drag.move(point, Offset.Zero)
                touch.drag.finish(Offset.Zero)
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (touch.active) {
                touch.drag.move(point, Offset.Zero)
            } else {
                val delta = point - touch.down
                val dx = if (touch.edge.horizontal != 0) delta.x else 0f
                val dy = if (touch.edge.bottom) delta.y else 0f
                val across = maxOf(abs(delta.x - dx), abs(delta.y - dy))
                if (touch.inside && across >= touch.slop && across > maxOf(abs(dx), abs(dy))) {
                    current.resizeTouch = null
                    return FloatingTouch.PASS
                }
                if (dx * dx + dy * dy >= touch.slop * touch.slop) {
                    if (!touch.drag.start(touch.down)) {
                        current.resizeTouch = null
                        return touch.dispatch
                    }
                    touch.active = true
                    endTouch(cancel = true)
                    touch.drag.move(point, Offset.Zero)
                    return if (touch.inside) FloatingTouch.INTERCEPT else FloatingTouch.HANDLE
                }
            }
        }
        return touch.dispatch
    }

    private fun FloatingBounds.contains(point: Offset): Boolean =
        point.x >= left && point.x < right && point.y >= top && point.y < bottom

    private fun cancelResize(current: Mount) {
        val gesture = current.resizeTouch ?: return
        current.resizeTouch = null
        if (gesture.active) gesture.drag.cancel()
    }

    private fun prepareTexture(current: Mount, content: FrameLayout) {
        if (current.width <= 0 || current.height <= 0) return
        endTouch(cancel = true)
        val next = DisplayTexture(content.context, current.width, current.height)
        val superseded = current.pending
        current.pending = next
        if (superseded != null) content.removeView(superseded)
        next.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                if (mount !== current || (current.pending !== next && current.visible !== next)) return
                next.sizeBuffer(texture)
                val surface = Surface(texture)
                next.producer = surface
                val target = Output(surface, next.bufferWidth, next.bufferHeight, content.resources.displayMetrics.densityDpi)
                output = target
                current.ready.complete(target)
                scheduleOutput()
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                next.sizeBuffer(texture)
            }

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                if (touch?.texture === next) endTouch(cancel = true)
                val surface = next.producer
                if (mount === current && current.pending == null && output?.surface === surface) {
                    output = null
                    scheduleOutput()
                }
                surface?.release()
                next.producer = null
                return true
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                if (current.pending !== next) {
                    if (current.visible === next && !current.firstFrame.isCompleted && taskId != null && texture.timestamp != 0L) {
                        current.firstFrame.complete(Unit)
                    }
                    return
                }
                if (texture.timestamp == 0L) return
                next.post {
                    if (mount !== current || current.pending !== next || next.producer == null) return@post
                    val geometry = projection
                    if (geometry != null && geometry.bufferWidth == next.bufferWidth && geometry.bufferHeight == next.bufferHeight) {
                        next.setProjection(geometry)
                    }
                    val previous = current.visible
                    current.visible = next
                    current.pending = null
                    if (previous != null) content.removeView(previous)
                    if (taskId != null) current.firstFrame.complete(Unit)
                }
            }
        }
        next.setOnTouchListener { _, event ->
            handleTouch(current, next, event)
            true
        }
        // Pie sizes the compositor's output from a new buffer queue. Keep the last frame in front until it draws.
        content.addView(next, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
    }

    private fun handleTouch(current: Mount, view: DisplayTexture, event: MotionEvent) {
        val action = event.actionMasked
        val screenX = event.rawX - event.x
        val screenY = event.rawY - event.y
        if (action == MotionEvent.ACTION_DOWN) {
            endTouch(cancel = true)
            val target = attached ?: return
            if (closing || current.moving || current.transitioning || taskId == null || current.visible !== view || target.surface !== view.producer ||
                output != target || view.width <= 0 || view.height <= 0) return
            val scaleX = view.logicalWidth.toFloat() / view.width
            val scaleY = view.logicalHeight.toFloat() / view.height
            touch = TouchStream(view, target, screenX, screenY, scaleX, scaleY)
            current.onTouchStarted(view.top + event.y.toInt())
        }
        val active = touch ?: return
        if (active.texture !== view || active.target != attached || mount !== current) return
        val dx = screenX - active.screenX
        val dy = screenY - active.screenY
        val transformed = if (dx == 0f && dy == 0f && active.scaleX == 1f && active.scaleY == 1f) null
        else MotionEvent.obtain(event)
        try {
            transformed?.apply {
                offsetLocation(dx, dy)
                if (active.scaleX != 1f || active.scaleY != 1f) {
                    transform(Matrix().apply { setScale(active.scaleX, active.scaleY) })
                }
            }
            val forwarded = transformed ?: event
            daemon.forwardLiveFloatTouch(owner, forwarded)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                endTouch(cancel = false)
                if (action == MotionEvent.ACTION_UP) current.onTouchFinished()
            } else {
                active.lastEvent?.recycle()
                active.lastEvent = MotionEvent.obtainNoHistory(forwarded)
            }
        } finally {
            transformed?.recycle()
        }
    }

    private fun endTouch(cancel: Boolean) {
        val active = touch ?: return
        touch = null
        val last = active.lastEvent ?: return
        try {
            if (cancel && taskId != null && attached == active.target) {
                last.action = MotionEvent.ACTION_CANCEL
                daemon.forwardLiveFloatTouch(owner, last)
            }
        } finally {
            last.recycle()
        }
    }

    fun unmount() {
        val current = mount ?: return
        cancelResize(current)
        endTouch(cancel = true)
        mount = null
        output = null
        overlay.remove(current.panel)
        scheduleOutput()
    }

    suspend fun close(dismiss: Boolean = false) {
        transport.withLock {
            if (taskId == null) return@withLock
            endTouch(cancel = true)
            closing = true
            try {
                if (dismiss) daemon.returnFloatingDisplayToBackground(owner) else daemon.closeLiveFloat(owner)
                taskId = null
                attached = null
            } finally {
                closing = false
            }
        }
        unmount()
    }

    fun dispose() {
        unmount()
        if (taskId != null) scope.launch {
            runCatching { close() }.onFailure { Log.w(TAG, "Could not return the floating task", it) }
        }
    }

    private fun scheduleOutput() {
        if (taskId == null || closing || update?.isActive == true || attached == output) return
        update = scope.launch {
            try {
                transport.withLock {
                    while (taskId != null && !closing) {
                        val next = output?.takeIf { it.surface.isValid }
                        if (next == null && output != null && mount != null) break
                        if (attached == next) break
                        daemon.configureFloatingDisplay(owner, next?.surface, next?.width ?: 0, next?.height ?: 0,
                            next?.dpi ?: 0)
                        attached = next
                        if (next != null && next === output) onOutputConfigured()
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Could not update the floating display surface", failure)
            }
        }
    }

    private companion object {
        const val TAG = "TekitLiveFloatingWindow"
        const val PREVIEW_MAX_SIDE = 960
    }
}
