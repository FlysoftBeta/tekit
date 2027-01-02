package app.tekit.dock

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate as animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.drawable.toBitmap
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.TekitAccessibilityService
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitPick
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.DockSplitStart
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FloatingAvailability
import app.tekit.protocol.FloatingDisplayTask
import app.tekit.protocol.FloatingLaunchLayout
import app.tekit.protocol.FloatingOrientation
import app.tekit.protocol.Methods
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.math.roundToInt

/** Dock owns the overlays and presentation of tasks hosted on independent Android displays. */
internal class FloatingWindows(private val runtime: ProductRuntime, private val scope: CoroutineScope) {
    private enum class Gesture { MOVE, RESIZE }

    private data class EdgeIcon(val image: ImageBitmap, val seed: Int)

    private class Entry(var app: DockSplitApp, val label: String, var bounds: FloatingBounds, var key: Int) {
        var icon by mutableStateOf<EdgeIcon?>(null)
        var iconJob: Job? = null
        var minimized = false
        var returningFullscreen = false
        var orientation: FloatingOrientation? = null
        var rotation: Int? = null
        var bufferSize = IntSize.Zero
        var projectionRefresh: Job? = null
        var inconsistentProjections = 0
        var useSquareDisplay = false
        var aspectLockedActivity by mutableStateOf<String?>(null)
        var freeResize by mutableStateOf(false)
        var live: LiveFloatingWindow? = null
        var frame: FloatingOverlay.Panel? = null
        var frameStyle by mutableStateOf<FloatingOverlay.Frame?>(null)
    }

    private class EdgeShelf {
        var edge by mutableStateOf(FloatingEdge.RIGHT)
        var entries by mutableStateOf<List<Entry>>(emptyList())
        var scroll by mutableStateOf(false)
        var shadow by mutableStateOf(false)
        var fraction = 0.5f
        var panel: FloatingOverlay.Panel? = null
    }

    private class ShelfDrag(val down: Offset, val origin: FloatingBounds, val originalFraction: Float) {
        var left = origin.left
        var posted = false
    }

    private class Drag(
        val entry: Entry,
        val gesture: Gesture,
        val origin: FloatingBounds,
        val area: FloatingBounds,
        val scene: FloatingBounds,
        val downOnScreen: Offset,
        val storedBounds: FloatingBounds,
        val zones: FloatingDropZones,
        val fixedAspect: Boolean,
        val resizeEdge: FloatingResizeEdge?,
    ) {
        var bounds = origin
        var pointer = downOnScreen
        var intent: FloatingDropIntent? = null
        var previewShown = false
        var posted = false
    }

    private data class EditorAnchor(val entry: Entry, val bottom: Int, val touchedAt: Long)

    private val daemon get() = runtime.daemonClient
    private val resizePreferences by lazy { runtime.appContext.getSharedPreferences("dock_floating_resize", Context.MODE_PRIVATE) }
    private val entries = linkedMapOf<Int, Entry>()
    private var draftKey = -1
    private val operations = Mutex()
    private var service: TekitAccessibilityService? = null
    private var overlay: FloatingOverlay? = null
    private val drawingOrder = mutableListOf<Entry>()
    private val shelf = EdgeShelf()
    private var dragging: Drag? = null
    private var shelfDrag: ShelfDrag? = null
    private var settling: Job? = null
    private var refresh: Job? = null
    private var dockOwner: Any? = null
    private var focusPromptOwner: Any? = null
    private val foreground = MutableStateFlow<Set<String>>(emptySet())
    val foregroundPackages = foreground.asStateFlow()
    private var keyboardTop: Int? = null
    private var lastTouch: EditorAnchor? = null
    private var imeEditor: EditorAnchor? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) overlay?.primaryDisplayChanged()
            windowsChanged()
        }
    }
    private val listener = ProductRuntime.Listener { snapshot ->
        if (!snapshot.daemonConnected || snapshot.state.notHydrated || snapshot.floating != FloatingAvailability.READY) {
            scope.launch { clear() }
        }
    }

    fun attach(owner: TekitAccessibilityService) {
        if (service === owner) return
        service = owner
        overlay = FloatingOverlay(owner)
        owner.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        runtime.addListener(listener)
    }

    fun detach(owner: TekitAccessibilityService) {
        if (service !== owner) return
        owner.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        runtime.removeListener(listener)
        clear()
        overlay?.close()
        overlay = null
        service = null
    }

    suspend fun open(app: DockSplitApp, label: String, handoff: FloatingHandoff? = null) = withContext(NonCancellable) {
        operations.withLock {
            val host = checkNotNull(overlay) { runtime.appContext.getString(R.string.floating_overlay_off) }
            check(runtime.snapshot.floating == FloatingAvailability.READY && runtime.snapshot.daemonConnected) {
                runtime.appContext.getString(R.string.floating_unavailable)
            }
            val old = entries.values.firstOrNull { it.matches(app) }
            if (old != null) {
                restore(old, host)
                return@withLock
            }
            val area = host.workArea()
            val shift = host.dp(34) * (drawingOrder.size % 5)
            val caption = host.captionHeight()
            val hint = try {
                daemon.call(Methods.DockFloatLaunchLayout, app)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Could not read the floating app's initial layout", failure)
                FloatingLaunchLayout()
            }
            val bounds = area.initialFloat(hint, caption).offsetBy(shift, shift).fitInside(area)
            val entry = Entry(app, label, bounds, app.taskId ?: draftKey--)
            entry.orientation = hint.orientation
            entry.bufferSize = bufferSize(host, entry)
            entries[entry.key] = entry
            try {
                restore(entry, host, handoff)
            } catch (failure: Exception) {
                forget(host, entry)
                throw failure
            }
        }
        windowsChanged()
    }

    fun windowsChanged() {
        if (entries.isEmpty() || refresh?.isActive == true) return
        refresh = scope.launch {
            delay(75)
            if (operations.isLocked || dragging != null || shelfDrag != null || settling?.isActive == true) return@launch
            val host = overlay ?: return@launch
            val area = host.workArea()
            val top = visibleKeyboardTop(area)
            if (top == null) imeEditor = null
            else if (keyboardTop == null) imeEditor = recentTouch()
            keyboardTop = top
            for (entry in drawingOrder) {
                val bounds = entry.bounds.fitInside(area)
                if (entry.bounds != bounds) {
                    entry.bounds = bounds
                }
                position(host, entry)
            }
            updateFrames(host)
            layoutShelf(host)
            syncVisibility()
            if (entries.values.none { it.live != null }) return@launch
            try {
                val alive = daemon.call(Methods.DockDisplayTasks, Unit).associateBy { it.taskId }
                if (operations.isLocked || dragging != null || shelfDrag != null || settling?.isActive == true) return@launch
                for (entry in entries.values.toList()) {
                    if (entry.live == null) continue
                    val task = alive[entry.app.taskId]
                    if (task == null) {
                        forget(host, entry)
                        continue
                    }
                    val activity = task.activity?.takeIf { task.resizable == false }
                    if (activity != entry.aspectLockedActivity) {
                        entry.freeResize = activity != null && resizePreferences.getBoolean(activity, false)
                        entry.aspectLockedActivity = activity
                    }
                    entry.orientation = task.orientation
                    syncProjection(host, entry, task)
                }
                updateFrames(host)
                layoutShelf(host)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Could not read floating tasks", failure)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun editorFocused(event: AccessibilityEvent) {
        val touch = recentTouch() ?: return
        val host = overlay ?: return
        if (touch.entry.app.packageName != event.packageName?.toString()) return
        val node = event.source ?: return
        try {
            if (!node.isEditable) return
            val body = touch.entry.bounds.height - host.captionHeight()
            val bounds = Rect().also(node::getBoundsInScreen)
            val bottom = touch.entry.live?.editorBottom(bounds.right, bounds.bottom) ?: return
            lastTouch = touch.copy(bottom = bottom.coerceIn(0, body))
            if (keyboardTop != null) {
                imeEditor = lastTouch
                windowsChanged()
            }
        } finally {
            node.recycle()
        }
    }

    private fun recentTouch(): EditorAnchor? = lastTouch?.takeIf {
        entries[it.entry.key] === it.entry && SystemClock.uptimeMillis() - it.touchedAt <= EDITOR_FOCUS_MS
    }

    fun setDockSheet(owner: Any) {
        if (dockOwner === owner) return
        dockOwner = owner
        syncVisibility()
    }

    fun taskIds(): Set<Int> = entries.values.mapNotNullTo(mutableSetOf()) { it.app.taskId }

    fun clearDockSheet(owner: Any) {
        if (dockOwner !== owner) return
        dockOwner = null
        syncVisibility()
    }

    fun setFocusPromptVisible(owner: Any, visible: Boolean) {
        if (visible) focusPromptOwner = owner
        else if (focusPromptOwner === owner) focusPromptOwner = null
        syncVisibility()
    }

    private fun syncVisibility() {
        foreground.value = drawingOrder.filterNot { it.minimized || it.returningFullscreen }
            .mapTo(mutableSetOf()) { it.app.packageName }
        val visible = dockOwner == null && focusPromptOwner == null &&
            service?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true
        val visibility = if (visible) View.VISIBLE else View.INVISIBLE
        val host = overlay ?: return
        for (entry in entries.values) {
            val entryVisible = visible && !entry.returningFullscreen
            val moving = dragging?.let { it.entry === entry && it.gesture == Gesture.MOVE } == true
            entry.live?.setVisible(entryVisible && (moving || keyboardTop == null || placement(host, entry).exposed))
            entry.frame?.view?.visibility = if (entryVisible) View.VISIBLE else View.INVISIBLE
        }
        shelf.panel?.view?.visibility = visibility
    }

    private fun mount(host: FloatingOverlay, entry: Entry) {
        val live = checkNotNull(entry.live)
        live.mount(
            placement = placement(host, entry),
            bufferSize = entry.bufferSize,
            label = entry.label,
            move = gesture(entry, Gesture.MOVE),
            resize = { edge -> gesture(entry, Gesture.RESIZE, edge) },
            actions = FloatingActions(
                maximize = { perform { maximize(entry) } },
                minimize = { perform { minimize(entry) } },
                close = { perform { close(entry) } },
                freeResize = { entry.freeResize.takeIf { entry.aspectLockedActivity != null } },
                setFreeResize = { enabled ->
                    entry.aspectLockedActivity?.let { activity ->
                        resizePreferences.edit().putBoolean(activity, enabled).apply()
                        entries.values.filter { it.aspectLockedActivity == activity }.forEach { it.freeResize = enabled }
                    }
                },
            ), onTouchStarted = { y ->
                settling?.cancel()
                lastTouch = EditorAnchor(entry, y + host.dp(12), SystemClock.uptimeMillis())
            }, onTouchFinished = {
            if (keyboardTop == null && drawingOrder.lastOrNull() !== entry && !operations.isLocked && dragging == null) {
                scope.launch {
                    yield()
                    if (keyboardTop == null && !operations.isLocked && dragging == null) raise(host, entry)
                }
            }
        })
    }

    private fun visibleKeyboardTop(area: FloatingBounds): Int? = service?.windows.orEmpty()
        .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        .map { window -> Rect().also(window::getBoundsInScreen) }
        .filter { it.width() >= area.width / 2 && it.top > area.top && it.top < area.bottom }
        .minOfOrNull { it.top }

    private fun presentationArea(host: FloatingOverlay): FloatingBounds {
        val area = host.workArea()
        val top = keyboardTop ?: return area
        return area.copy(bottom = top.coerceIn(minOf(area.top + host.dp(140), area.bottom), area.bottom))
    }

    private fun placement(host: FloatingOverlay, entry: Entry, bounds: FloatingBounds = entry.bounds,
                          area: FloatingBounds = host.workArea()): FloatingPlacement =
        bounds.placeWithKeyboard(area, keyboardTop, imeEditor?.takeIf { it.entry === entry }?.bottom,
            host.captionHeight(), host.dp(12))

    private fun position(host: FloatingOverlay, entry: Entry) =
        entry.live?.move(placement(host, entry), entry.bufferSize)

    private fun previewPlacement(host: FloatingOverlay, drag: Drag): FloatingPlacement =
        placement(host, drag.entry, drag.bounds.offsetBy(0, drag.storedBounds.top - drag.origin.top))

    private fun raise(host: FloatingOverlay, entry: Entry) {
        if (entry !in drawingOrder || drawingOrder.lastOrNull() === entry) return
        entry.live?.unmount()
        drawingOrder.remove(entry)
        drawingOrder.add(entry)
        mount(host, entry)
        updateFrames(host)
    }

    private fun updateFrames(host: FloatingOverlay, resizing: Drag? = null, moving: Entry? = null) {
        val area = host.workArea()
        val pad = host.shadowPadding()
        val windows = drawingOrder.map { entry ->
            if (resizing?.entry === entry) previewPlacement(host, resizing) else placement(host, entry)
        }
        for ((index, entry) in drawingOrder.withIndex()) {
            val current = windows[index]
            if (!current.exposed || entry === moving || entry.live?.hasIntegratedFrame == true) {
                removeFrame(host, entry)
                continue
            }
            val bounds = current.viewport
            val outer = FloatingBounds(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad)
            val shadow = area.contains(outer)
            val panel = when {
                resizing?.entry === entry -> FloatingBounds(
                    maxOf(area.left, outer.left), maxOf(area.top, outer.top), area.right, area.bottom,
                )
                shadow -> outer
                else -> bounds
            }
            val clipped = keyboardTop?.let { panel.copy(bottom = minOf(panel.bottom, it)) } ?: panel
            val occlusion = windows.drop(index + 1).filter { it.exposed }.map { it.window }
            val visible = clipped.visiblePieces(occlusion)
            if (visible.isEmpty()) {
                removeFrame(host, entry)
                continue
            }
            entry.frameStyle = FloatingOverlay.Frame(bounds, visible, shadow)
            val previous = entry.frame
            if (previous == null) {
                entry.frame = host.add(clipped, "Tekit floating frame", touchable = false) {
                    FloatingFrame { entry.frameStyle }
                }
            } else {
                host.move(previous, clipped)
            }
        }
        syncVisibility()
    }

    private fun layoutShelf(host: FloatingOverlay) {
        shelf.entries = entries.values.filter { it.minimized }
        if (shelf.entries.isEmpty()) {
            host.remove(shelf.panel)
            shelf.panel = null
            return
        }
        if (shelf.panel == null) {
            val drag = shelfGesture(host)
            val panel = host.add(shelfBounds(host), "Tekit floating edge", clipTouch = true) {
                val items = shelf.entries.map { entry ->
                    FloatingEdgeItem(entry.key, entry.label, entry.icon?.image, entry.icon?.seed) {
                        perform { restore(entry, host) }
                    }
                }
                FloatingEdgeShelf(shelf.edge, items, shelf.scroll, shelf.shadow, drag)
            }
            shelf.panel = panel
            shelf.shadow = panel.touchRegion != null
        }
        positionShelf(host)
        syncVisibility()
    }

    private fun shelfBounds(host: FloatingOverlay, count: Int = shelf.entries.size): FloatingBounds {
        val work = host.workArea()
        val centerY = work.top + work.height * shelf.fraction
        val anchored = presentationArea(host).edgeShelf(shelf.edge, centerY, host.dp(EDGE_TAB_SIZE_DP), count)
        val left = shelfDrag?.left?.coerceIn(work.left, work.right - anchored.width) ?: anchored.left
        return anchored.offsetBy(left - anchored.left, 0)
    }

    private fun positionShelf(host: FloatingOverlay) {
        val panel = shelf.panel ?: return
        val touch = shelfBounds(host)
        shelf.scroll = touch.height < host.dp(EDGE_TAB_SIZE_DP) * shelf.entries.size
        val margin = if (shelf.shadow) host.dp(EDGE_SHADOW_DP) else 0
        val outer = if (shelf.edge == FloatingEdge.LEFT) touch.copy(right = touch.right + margin)
            else touch.copy(left = touch.left - margin)
        host.move(panel, outer.copy(top = outer.top - margin, bottom = outer.bottom + margin), touch)
    }

    private fun shelfGesture(host: FloatingOverlay) = FloatingDrag(
        start = { pointer ->
            if (operations.isLocked || dragging != null || shelfDrag != null) false else {
                shelfDrag = ShelfDrag(pointer, shelfBounds(host), shelf.fraction)
                true
            }
        },
        move = { pointer, _ ->
            val drag = shelfDrag
            if (drag != null) {
                val area = host.workArea()
                val delta = pointer - drag.down
                drag.left = drag.origin.left + delta.x.roundToInt()
                if (!shelf.scroll) {
                    val centerY = drag.origin.top + drag.origin.height / 2f + delta.y
                    shelf.fraction = ((centerY - area.top) / area.height).coerceIn(0f, 1f)
                }
                if (!drag.posted) {
                    drag.posted = true
                    shelf.panel?.view?.postOnAnimation {
                        drag.posted = false
                        if (shelfDrag === drag) positionShelf(host)
                    }
                }
            }
        },
        finish = { finishShelfDrag(host, cancelled = false) },
        cancel = { finishShelfDrag(host, cancelled = true) },
    )

    private fun finishShelfDrag(host: FloatingOverlay, cancelled: Boolean) {
        val drag = shelfDrag ?: return
        if (cancelled) {
            shelf.fraction = drag.originalFraction
        } else {
            val area = host.workArea()
            val center = drag.left + drag.origin.width / 2f
            shelf.edge = if (center < area.left + area.width / 2f) FloatingEdge.LEFT else FloatingEdge.RIGHT
        }
        shelfDrag = null
        positionShelf(host)
        windowsChanged()
    }

    suspend fun minimizeForFocus(packages: Set<String>) = operations.withLock {
        drawingOrder.toList().filter { it.app.packageName in packages }.forEach { minimize(it, animate = false) }
    }

    private suspend fun minimize(entry: Entry, animate: Boolean = true) {
        val host = overlay ?: return
        if (entry !in drawingOrder) return
        entry.projectionRefresh?.cancel()
        val area = host.workArea()
        if (shelf.entries.isEmpty()) {
            shelf.fraction = ((entry.bounds.top + entry.bounds.height / 2f - area.top) / area.height).coerceIn(0f, 1f)
        }
        loadIcon(entry)
        if (animate && keyboardTop == null) {
            val target = shelfBounds(host, shelf.entries.size + 1)
            val side = host.dp(EDGE_TAB_SIZE_DP).coerceAtMost(target.height)
            val index = entries.values.takeWhile { it !== entry }.count { it.minimized }
            val top = (target.top + side * index).coerceAtMost(target.bottom - side)
            animateWindow(host, entry, target.copy(top = top, bottom = top + side), Offset.Zero)
        }
        entry.minimized = true
        entry.live?.unmount()
        drawingOrder.remove(entry)
        removeFrame(host, entry)
        updateFrames(host)
        layoutShelf(host)
    }

    private suspend fun restore(entry: Entry, host: FloatingOverlay, handoff: FloatingHandoff? = null) {
        if (entry in drawingOrder) {
            raise(host, entry)
            return
        }
        entry.bounds = entry.bounds.fitInside(host.workArea())
        val existing = entry.live
        if (existing == null) entry.live = LiveFloatingWindow(host, daemon, scope) {
            refreshProjection(entry)
        }
        var cover: FloatingOverlay.Panel? = null
        try {
            mount(host, entry)
            if (existing == null) {
                if (handoff != null) {
                    cover = runCatching { host.showHandoff(handoff) }
                        .onFailure { Log.w(TAG, "Could not show the floating transition", it) }.getOrNull()
                }
                val taskId = checkNotNull(entry.live).open(entry.app)
                refreshProjection(entry)
                entries.remove(entry.key)
                entry.app = entry.app.copy(taskId = taskId)
                entry.key = taskId
                entries[taskId] = entry
            }
        } catch (failure: Exception) {
            host.remove(cover)
            if (existing == null) {
                entry.live?.dispose()
                entry.live = null
            } else {
                existing.unmount()
            }
            throw failure
        }
        cover?.let { fadeHandoff(host, it, live = entry.live) }
        entry.minimized = false
        drawingOrder.add(entry)
        updateFrames(host)
        animatePresence(entry, entering = true)
        layoutShelf(host)
    }

    private suspend fun close(entry: Entry) {
        val host = overlay ?: return
        val live = entry.live
        if (live != null) {
            if (!entry.minimized) {
                animatePresence(entry, entering = false)
                delay(PRESENCE_MS)
            }
            try {
                live.close(dismiss = true)
            } catch (failure: Exception) {
                animatePresence(entry, entering = true)
                throw failure
            }
        }
        forget(host, entry)
        updateFrames(host)
        layoutShelf(host)
    }

    private suspend fun maximize(entry: Entry) {
        val host = overlay ?: return
        host.hidePreview()
        val orientation = entry.orientation?.takeUnless { host.display().matchesOrientation(it) }
        var cover = orientation?.let {
            runCatching {
                entry.live?.captureFrame()?.let { frame -> host.showHandoff(FloatingHandoff(frame), ContentScale.Fit) }
            }.onFailure { Log.w(TAG, "Could not show the fullscreen transition", it) }.getOrNull()
        }
        entry.returningFullscreen = true
        try {
            syncVisibility()
            // Let the window traversal hide the overlay before Pie snapshots the screen for rotation.
            withTimeoutOrNull(FULLSCREEN_HIDE_TIMEOUT_MS) {
                cover?.awaitPreDraw()
                awaitFrame()
                awaitFrame()
            }
            if (entries[entry.key] !== entry) return
            returnToMainDisplay(entry)
            cover?.let { fadeHandoff(host, it, orientation = orientation) }
            cover = null
        } finally {
            host.remove(cover)
            entry.returningFullscreen = false
            if (entries[entry.key] === entry) syncVisibility()
        }
    }

    private fun FloatingBounds.matchesOrientation(orientation: FloatingOrientation) = when (orientation) {
        FloatingOrientation.PORTRAIT -> height >= width
        FloatingOrientation.LANDSCAPE -> width >= height
    }

    private fun fadeHandoff(
        host: FloatingOverlay,
        panel: FloatingOverlay.Panel,
        live: LiveFloatingWindow? = null,
        orientation: FloatingOrientation? = null,
    ) {
        scope.launch {
            try {
                val started = SystemClock.uptimeMillis()
                val deadline = started + HANDOFF_MAX_HOLD_MS
                live?.awaitFirstFrame(HANDOFF_FRAME_TIMEOUT_MS)
                while (true) {
                    val now = SystemClock.uptimeMillis()
                    val settledAt = maxOf(started, host.handoffViewportChangedAt) + HANDOFF_SETTLE_MS
                    if (now >= deadline) break
                    if (now >= settledAt && (orientation == null || host.display().matchesOrientation(orientation))) break
                    val nextCheck = if (now < settledAt) settledAt else now + HANDOFF_LAYOUT_CHECK_MS
                    delay(minOf(nextCheck, deadline) - now)
                }
                panel.view.animate().alpha(0f).setDuration(PRESENCE_MS).start()
                delay(PRESENCE_MS)
            } finally {
                host.remove(panel)
            }
        }
    }

    private suspend fun returnToMainDisplay(entry: Entry) {
        val host = overlay ?: return
        host.hidePreview()
        entry.live?.close()
        forget(host, entry)
        updateFrames(host)
        layoutShelf(host)
    }

    private suspend fun split(entry: Entry, side: DockSplitSide) {
        val app = entry.app
        returnToMainDisplay(entry)
        daemon.dockSplitStart(DockSplitStart(app, side))
    }

    suspend fun startSplit(app: DockSplitApp, side: DockSplitSide) = operations.withLock {
        val entry = entries.values.firstOrNull { it.matches(app) }
        if (entry == null) daemon.dockSplitStart(DockSplitStart(app, side)) else split(entry, side)
    }

    suspend fun pickSplit(app: DockSplitApp, dockTaskId: Int) = operations.withLock {
        val entry = entries.values.firstOrNull { it.matches(app) }
        val target = entry?.app ?: app
        if (entry != null) returnToMainDisplay(entry)
        daemon.dockSplitPick(DockSplitPick(target, dockTaskId))
    }

    private fun Entry.matches(target: DockSplitApp): Boolean =
        if (target.taskId != null) app.taskId == target.taskId else app.packageName == target.packageName

    private fun gesture(entry: Entry, kind: Gesture, edge: FloatingResizeEdge? = null) = FloatingDrag(
        start = { pointer -> beginDrag(entry, kind, pointer, edge) },
        move = ::moveDrag,
        finish = ::finishDrag,
        cancel = ::cancelDrag,
    )

    private fun beginDrag(entry: Entry, kind: Gesture, pointer: Offset, edge: FloatingResizeEdge?): Boolean {
        val host = overlay ?: return false
        if (operations.isLocked || dragging != null || shelfDrag != null || entries[entry.key] !== entry) return false
        settling?.cancel()
        val origin = placement(host, entry).viewport
        val area = host.workArea()
        val zones = FloatingDropZones(area, host.dp(20), minOf(host.dp(220), area.height * 2 / 5),
            host.dp(32).toFloat(), (area.height * 0.19f).coerceIn(host.dp(92).toFloat(), host.dp(142).toFloat()),
            host.dp(86).toFloat())
        val drag = Drag(entry, kind, origin, area, presentationArea(host), pointer, entry.bounds, zones,
            fixedAspect = kind == Gesture.RESIZE && entry.aspectLockedActivity != null && !entry.freeResize,
            resizeEdge = edge)
        host.hidePreview()
        dragging = drag
        return true
    }

    private fun moveDrag(pointer: Offset, velocity: Offset) {
        val host = overlay ?: return
        val drag = dragging ?: return
        drag.pointer = pointer
        val delta = pointer - drag.downOnScreen
        val dx = delta.x.roundToInt()
        val dy = delta.y.roundToInt()
        val area = drag.area
        drag.bounds = if (drag.gesture == Gesture.RESIZE) {
            drag.origin.fitInside(area).resizeInside(
                area, dx, dy, host.dp(250), host.dp(224), edge = requireNotNull(drag.resizeEdge),
                caption = host.captionHeight(), fixedAspect = drag.fixedAspect, orientation = drag.entry.orientation,
            )
        } else {
            drag.origin.offsetBy(dx, dy).fitInside(area)
        }
        if (drag.gesture == Gesture.MOVE) {
            val intent = drag.zones.intention(drag.downOnScreen, pointer, velocity, drag.bounds)?.let {
                it.copy(progress = (it.progress * 24).toInt() / 24f)
            }
            if (!drag.previewShown || intent != drag.intent) {
                drag.intent = intent
                drag.previewShown = true
                paintDrag(drag)
            }
        }
        if (drag.posted) return
        val live = drag.entry.live ?: return
        val view = live.view ?: return
        drag.posted = true
        view.postOnAnimation {
            drag.posted = false
            if (dragging !== drag) return@postOnAnimation
            if (drag.gesture == Gesture.RESIZE) {
                live.previewResize(previewPlacement(host, drag), drag.scene)
                updateFrames(host, resizing = drag)
            } else {
                updateMoveBounds(drag)
                previewMovement(host, drag.entry, drag.area, drag.scene)
            }
        }
    }

    private fun updateMoveBounds(drag: Drag) {
        val dx = drag.bounds.left - drag.origin.left
        val dy = drag.bounds.top - drag.origin.top
        drag.entry.bounds = drag.storedBounds.offsetBy(dx, dy).fitInside(drag.area)
    }

    private fun previewMovement(host: FloatingOverlay, entry: Entry, area: FloatingBounds, scene: FloatingBounds) {
        val live = entry.live ?: return
        live.previewMove(placement(host, entry, area = area), scene)
        if (drawingOrder.size > 1) updateFrames(host, moving = entry) else removeFrame(host, entry)
    }

    private fun paintDrag(drag: Drag) {
        val host = overlay ?: return
        val intent = drag.intent
        val target = intent?.target
        host.showPreview(FloatingOverlay.Preview(
            target = target, targetBounds = target?.let { dropBounds(host, drag, it) },
            targetProgress = intent?.progress ?: 0f, splitStrips = listOf(drag.zones.start, drag.zones.end)))
    }

    private fun dropBounds(host: FloatingOverlay, drag: Drag, target: FloatingDrop): FloatingBounds {
        val side = target.splitSide
        return if (side != null) {
            val area = host.workArea()
            val start = side == DockSplitSide.START
            if (area.width >= area.height) {
                if (start) area.copy(right = area.left + area.width / 2) else area.copy(left = area.left + area.width / 2)
            } else {
                if (start) area.copy(bottom = area.top + area.height / 2) else area.copy(top = area.top + area.height / 2)
            }
        } else {
            drag.area
        }
    }

    private fun finishDrag(velocity: Offset) {
        val drag = dragging ?: return
        dragging = null
        val host = overlay ?: return
        val entry = drag.entry
        if (operations.isLocked) {
            restoreDrag(host, drag)
            host.hidePreview()
            return
        }
        perform {
            var moving = false
            try {
                val area = host.workArea()
                if (area != drag.area) {
                    restoreDrag(host, drag)
                    return@perform
                }
                if (drag.gesture == Gesture.MOVE) updateMoveBounds(drag)
                val target = if (drag.gesture == Gesture.MOVE) {
                    drag.zones.intention(drag.downOnScreen, drag.pointer, velocity, drag.bounds)?.takeIf { it.armed }?.target
                } else null
                val side = target?.splitSide
                if (target != null && keyboardTop == null) animateWindow(host, entry, dropBounds(host, drag, target), velocity)
                if (host.workArea() != area) {
                    restoreDrag(host, drag)
                    return@perform
                }
                if (side != null) {
                    split(entry, side)
                } else if (target == FloatingDrop.MAXIMIZE) {
                    maximize(entry)
                } else if (drag.gesture == Gesture.MOVE) {
                    if (keyboardTop == null) {
                        val bringForward = drag.bounds != drag.origin
                        moving = settleMove(host, entry, area, velocity, bringForward)
                        if (!moving && bringForward) raise(host, entry)
                    }
                } else {
                    if (drag.bounds != drag.origin) {
                        entry.bounds = drag.bounds.offsetBy(0, drag.storedBounds.top - drag.origin.top).fitInside(area)
                        entry.bufferSize = bufferSize(host, entry)
                        entry.inconsistentProjections = 0
                        if (keyboardTop == null) raise(host, entry)
                    }
                    position(host, entry)
                    updateFrames(host)
                }
            } finally {
                if (!moving && entries[entry.key] === entry && !entry.minimized) {
                    position(host, entry)
                    updateFrames(host)
                }
                host.hidePreview()
            }
        }
    }

    private fun bufferSize(host: FloatingOverlay, entry: Entry): IntSize {
        val width = entry.bounds.width
        val height = entry.bounds.height - host.captionHeight()
        if (entry.useSquareDisplay) {
            val side = minOf(width, height)
            return IntSize(side, side)
        }
        val transpose = when (entry.rotation) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> true
            null -> entry.orientation != null && (width > height) != host.naturalLandscape()
            else -> false
        }
        return if (transpose) IntSize(height, width) else IntSize(width, height)
    }

    private fun refreshProjection(entry: Entry) {
        entry.projectionRefresh?.cancel()
        entry.projectionRefresh = scope.launch {
            for (pause in PROJECTION_REFRESH_MS) {
                delay(pause)
                if (entries[entry.key] !== entry || entry.minimized) break
                windowsChanged()
            }
        }
    }

    private fun syncProjection(host: FloatingOverlay, entry: Entry, task: FloatingDisplayTask) {
        val live = entry.live ?: return
        val projection = task.projection ?: return
        if (entry.minimized || projection.bufferWidth != entry.bufferSize.width ||
            projection.bufferHeight != entry.bufferSize.height || !live.projection(projection)) return
        entry.rotation = projection.rotation

        // An OEM that leaves the projection unrotated can otherwise crop an entire axis.
        val transposed = projection.width != projection.height &&
            task.width == projection.height && task.height == projection.width
        if (transposed) {
            if (++entry.inconsistentProjections >= 2 && !entry.useSquareDisplay) {
                entry.useSquareDisplay = true
                entry.bufferSize = bufferSize(host, entry)
                position(host, entry)
            }
            return
        }
        entry.inconsistentProjections = 0
        if (keyboardTop != null || projection.width != task.width || projection.height != task.height) return
        val area = host.workArea()
        val previous = entry.bounds
        val rotated = previous.fitDisplayOrientation(area, projection.width, projection.height, host.captionHeight())
        if (rotated != previous) {
            entry.bounds = rotated.offsetBy(
                previous.left - rotated.left + (previous.width - rotated.width) / 2,
                previous.top - rotated.top + (previous.height - rotated.height) / 2,
            ).fitInside(area)
            position(host, entry)
        }
    }

    private fun settleMove(host: FloatingOverlay, entry: Entry, area: FloatingBounds, velocity: Offset,
                           bringForward: Boolean): Boolean {
        val from = entry.bounds
        val maxTravel = host.dp(144).toFloat()
        val projected = velocity * FLOATING_PROJECTION_SECONDS
        val to = from.offsetBy(projected.x.coerceIn(-maxTravel, maxTravel).roundToInt(),
            projected.y.coerceIn(-maxTravel, maxTravel).roundToInt()).fitInside(area)
        if (Offset((to.left - from.left).toFloat(), (to.top - from.top).toFloat()).getDistance() < host.dp(8)) return false
        val union = FloatingBounds(minOf(from.left, to.left), minOf(from.top, to.top),
            maxOf(from.right, to.right), maxOf(from.bottom, to.bottom)).outset(host.shadowPadding())
        val scene = FloatingBounds(maxOf(union.left, area.left), maxOf(union.top, area.top),
            minOf(union.right, area.right), minOf(union.bottom, area.bottom))
        val offset = Animatable(Offset(from.left.toFloat(), from.top.toFloat()), Offset.VectorConverter)
        val startVelocity = Offset(
            (to.left - from.left) / FLOATING_PROJECTION_SECONDS,
            (to.top - from.top) / FLOATING_PROJECTION_SECONDS,
        )
        settling = scope.launch(AndroidUiDispatcher.Main, start = CoroutineStart.UNDISPATCHED) {
            try {
                offset.animateTo(Offset(to.left.toFloat(), to.top.toFloat()), spring(dampingRatio = 1f, stiffness = 480f),
                    initialVelocity = startVelocity) {
                    if (host.workArea() != area || entries[entry.key] !== entry) return@animateTo
                    entry.bounds = from.offsetBy(value.x.roundToInt() - from.left, value.y.roundToInt() - from.top).fitInside(area)
                    previewMovement(host, entry, area, scene)
                }
                if (bringForward && entries[entry.key] === entry && host.workArea() == area) raise(host, entry)
            } finally {
                if (entries[entry.key] === entry && !entry.minimized && dragging?.entry !== entry) {
                    position(host, entry)
                    updateFrames(host, moving = dragging?.takeIf { it.gesture == Gesture.MOVE }?.entry)
                    windowsChanged()
                }
            }
        }
        return true
    }

    private suspend fun animateWindow(host: FloatingOverlay, entry: Entry, to: FloatingBounds, velocity: Offset) {
        val live = entry.live ?: return
        val area = host.workArea()
        val from = placement(host, entry).viewport
        val scene = FloatingBounds(minOf(from.left, to.left), minOf(from.top, to.top),
            maxOf(from.right, to.right), maxOf(from.bottom, to.bottom))
        val travel = Offset((to.left + to.right - from.left - from.right) / 2f,
            (to.top + to.bottom - from.top - from.bottom) / 2f)
        val speed = if (travel == Offset.Zero) 0f else
            ((velocity.x * travel.x + velocity.y * travel.y) / travel.getDistanceSquared()).coerceIn(0f, 5f)
        host.hidePreview()
        removeFrame(host, entry)
        withContext(AndroidUiDispatcher.Main) {
            animateFloat(initialValue = 0f, targetValue = 1f, initialVelocity = speed,
                animationSpec = spring(dampingRatio = 1f, stiffness = 770f)) { value, _ ->
                if (host.workArea() == area) live.previewTransition(from.interpolate(to, value.coerceIn(0f, 1f)), scene)
            }
        }
    }

    private fun cancelDrag() {
        val drag = dragging
        dragging = null
        overlay?.let { host ->
            drag?.let { restoreDrag(host, it) }
            host.hidePreview()
        }
        windowsChanged()
    }

    private fun restoreDrag(host: FloatingOverlay, drag: Drag) {
        drag.entry.bounds = drag.storedBounds
        position(host, drag.entry)
        updateFrames(host)
    }

    private fun animatePresence(entry: Entry, entering: Boolean) {
        for (view in listOfNotNull(entry.live?.view, entry.frame?.view)) {
            view.animate().cancel()
            if (entering) {
                view.alpha = 0.45f
                view.scaleX = 0.97f
                view.scaleY = 0.97f
            }
            val scale = if (entering) 1f else 0.97f
            view.animate().alpha(if (entering) 1f else 0f).scaleX(scale).scaleY(scale)
                .setDuration(PRESENCE_MS).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun loadIcon(entry: Entry) {
        if (entry.icon != null || entry.iconJob?.isActive == true) return
        entry.iconJob = scope.launch {
            entry.icon = withContext(Dispatchers.IO) {
                runCatching {
                    val image = runtime.appContext.packageManager.getApplicationIcon(entry.app.packageName)
                        .toBitmap(64, 64).asImageBitmap()
                    EdgeIcon(image, TileColor.seed(image))
                }.getOrNull()
            }
        }
    }

    private fun perform(action: suspend () -> Unit) {
        if (operations.isLocked) return
        settling?.cancel()
        scope.launch {
            operations.withLock {
                try {
                    action()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Log.w(TAG, "floating task operation failed", failure)
                    val message = runtime.appContext.getString(R.string.floating_failed, failure.message.orEmpty())
                    Toast.makeText(runtime.appContext, message, Toast.LENGTH_LONG).show()
                } finally {
                    overlay?.hidePreview()
                }
            }
            windowsChanged()
        }
    }

    private fun removeFrame(host: FloatingOverlay, entry: Entry) {
        host.remove(entry.frame)
        entry.frame = null
        entry.frameStyle = null
    }

    private fun forget(host: FloatingOverlay, entry: Entry) {
        entry.projectionRefresh?.cancel()
        entry.live?.dispose()
        entry.live = null
        removeFrame(host, entry)
        drawingOrder.remove(entry)
        entries.remove(entry.key)
        entry.iconJob?.cancel()
        if (entries.isEmpty()) host.hidePreview()
    }

    private fun clear() {
        settling?.cancel()
        refresh?.cancel()
        dragging = null
        shelfDrag = null
        shelf.edge = FloatingEdge.RIGHT
        keyboardTop = null
        lastTouch = null
        imeEditor = null
        overlay?.let { host ->
            entries.values.toList().forEach { forget(host, it) }
            layoutShelf(host)
            host.hidePreview()
        }
        drawingOrder.clear()
        entries.clear()
        foreground.value = emptySet()
    }

    private companion object {
        const val TAG = "TekitFloatingWindows"
        const val PRESENCE_MS = 150L
        const val HANDOFF_SETTLE_MS = 320L
        const val HANDOFF_FRAME_TIMEOUT_MS = 650L
        const val HANDOFF_MAX_HOLD_MS = 1_000L
        const val HANDOFF_LAYOUT_CHECK_MS = 32L
        const val FULLSCREEN_HIDE_TIMEOUT_MS = 160L
        const val EDITOR_FOCUS_MS = 1_500L
        val PROJECTION_REFRESH_MS = longArrayOf(100, 160, 320, 600)
    }
}
