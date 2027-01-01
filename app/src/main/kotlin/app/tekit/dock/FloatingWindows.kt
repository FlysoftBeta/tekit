package app.tekit.dock

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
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
import androidx.compose.ui.platform.AndroidUiDispatcher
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
import app.tekit.protocol.Methods
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.roundToInt

/** Dock owns the overlays and presentation of tasks hosted on independent Android displays. */
internal class FloatingWindows(private val runtime: ProductRuntime, private val scope: CoroutineScope) {
    private enum class Presentation { EXPANDED, COMPACT, EDGE }
    private enum class Gesture { MOVE, RESIZE, CARD }

    private class Entry(var app: DockSplitApp, val label: String, var bounds: FloatingBounds, var key: Int) {
        var image by mutableStateOf<ImageBitmap?>(null)
        var appIcon by mutableStateOf<ImageBitmap?>(null)
        var snapshotJob: Job? = null
        var corner = FloatingCorner.BOTTOM_RIGHT
        var presentation = Presentation.COMPACT
        var fitResizedOrientation = false
        var live: LiveFloatingWindow? = null
        var frame: FloatingOverlay.Panel? = null
        var frameStyle by mutableStateOf<FloatingOverlay.Frame?>(null)
        var card: FloatingOverlay.Panel? = null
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
    ) {
        var bounds = origin
        var pointer = downOnScreen
        var intent: FloatingDropIntent? = null
        var previewShown = false
        var posted = false
    }

    private data class EditorAnchor(val entry: Entry, val bottom: Int, val touchedAt: Long)

    private val daemon get() = runtime.daemonClient
    private val entries = linkedMapOf<Int, Entry>()
    private var draftKey = -1
    private val operations = Mutex()
    private var service: TekitAccessibilityService? = null
    private var overlay: FloatingOverlay? = null
    private val drawingOrder = mutableListOf<Entry>()
    private var dragging: Drag? = null
    private var animation: ValueAnimator? = null
    private var settling: Job? = null
    private var refresh: Job? = null
    private var dockOwner: Any? = null
    private var keyboardTop: Int? = null
    private var lastTouch: EditorAnchor? = null
    private var imeEditor: EditorAnchor? = null
    private val listener = ProductRuntime.Listener { snapshot ->
        if (!snapshot.daemonConnected || snapshot.state.notHydrated || snapshot.floating != FloatingAvailability.READY) {
            scope.launch { clear() }
        }
    }

    fun attach(owner: TekitAccessibilityService) {
        if (service === owner) return
        service = owner
        overlay = FloatingOverlay(owner)
        runtime.addListener(listener)
    }

    fun detach(owner: TekitAccessibilityService) {
        if (service !== owner) return
        runtime.removeListener(listener)
        clear()
        overlay?.close()
        overlay = null
        service = null
    }

    suspend fun open(app: DockSplitApp, label: String, compact: Boolean) = withContext(NonCancellable) {
        operations.withLock {
            val host = checkNotNull(overlay) { runtime.appContext.getString(R.string.floating_overlay_off) }
            check(runtime.snapshot.floating == FloatingAvailability.READY && runtime.snapshot.daemonConnected) {
                runtime.appContext.getString(R.string.floating_unavailable)
            }
            val old = entries.values.firstOrNull { it.matches(app) }
            if (old != null) {
                when {
                    !compact -> restore(old, host)
                    old.presentation == Presentation.EXPANDED -> minimize(old, Presentation.COMPACT)
                    old.presentation == Presentation.EDGE -> {
                        removeCard(host, old)
                        old.presentation = Presentation.COMPACT
                        layoutCards(host)
                    }
                }
                return@withLock
            }
            val area = host.workArea()
            val shift = host.dp(34) * (drawingOrder.size % 5)
            val caption = host.captionHeight()
            val side = minOf(area.width, area.height - caption) * 68 / 100
            val bounds = area.centered(side, side + caption).offsetBy(shift, shift).fitInside(area)
            val entry = Entry(app, label, bounds, app.taskId ?: draftKey--)
            entries[entry.key] = entry
            if (compact) {
                layoutCards(host)
                refreshSnapshot(entry)
            } else {
                try {
                    restore(entry, host)
                } catch (failure: Exception) {
                    forget(host, entry)
                    throw failure
                }
            }
        }
        windowsChanged()
    }

    fun windowsChanged() {
        if (entries.isEmpty() || refresh?.isActive == true) return
        refresh = scope.launch {
            delay(75)
            if (operations.isLocked || dragging != null || animation != null || settling?.isActive == true) return@launch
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
            layoutCards(host)
            syncVisibility()
            if (entries.values.none { it.live != null }) return@launch
            try {
                val alive = daemon.call(Methods.DockDisplayTasks, Unit).associateBy { it.taskId }
                if (operations.isLocked || dragging != null || settling?.isActive == true) return@launch
                for (entry in entries.values.toList()) {
                    if (entry.live == null) continue
                    val task = alive[entry.app.taskId]
                    if (task == null) {
                        forget(host, entry)
                    } else if (keyboardTop == null && entry.fitResizedOrientation && entry.presentation == Presentation.EXPANDED) {
                        val bounds = entry.bounds.fitDisplayOrientation(area, task.width, task.height, host.captionHeight())
                        val caption = host.captionHeight()
                        if (entry.bounds.width == task.width && entry.bounds.height - caption == task.height) {
                            entry.fitResizedOrientation = false
                        } else if (entry.bounds.width == task.height && entry.bounds.height - caption == task.width &&
                            entry.bounds != bounds) {
                            entry.fitResizedOrientation = false
                            entry.bounds = bounds
                            position(host, entry)
                        }
                    }
                }
                updateFrames(host)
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
            if (bounds.bottom !in 1..body || bounds.right !in 1..touch.entry.bounds.width) return
            lastTouch = touch.copy(bottom = bounds.bottom)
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

    fun clearDockSheet(owner: Any) {
        if (dockOwner !== owner) return
        dockOwner = null
        syncVisibility()
    }

    private fun syncVisibility() {
        val visible = dockOwner == null && service?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true
        val visibility = if (visible) View.VISIBLE else View.INVISIBLE
        val host = overlay ?: return
        for (entry in entries.values) {
            val moving = dragging?.let { it.entry === entry && it.gesture == Gesture.MOVE } == true
            entry.live?.setVisible(visible && (moving || keyboardTop == null || placement(host, entry).exposed))
            entry.frame?.view?.visibility = visibility
            entry.card?.view?.visibility = visibility
        }
    }

    private fun mount(host: FloatingOverlay, entry: Entry) {
        val live = checkNotNull(entry.live)
        live.mount(
            placement = placement(host, entry),
            taskBounds = entry.bounds,
            label = entry.label,
            move = gesture(entry, Gesture.MOVE),
            resize = gesture(entry, Gesture.RESIZE),
            actions = FloatingActions(
                maximize = { perform { maximize(entry) } },
                compact = { perform { minimize(entry, Presentation.COMPACT) } },
                minimize = { perform { minimize(entry, Presentation.EDGE) } },
                close = { perform { close(entry) } },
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
        entry.live?.move(placement(host, entry), entry.bounds)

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

    private fun showCard(host: FloatingOverlay, entry: Entry) {
        if (entry.presentation == Presentation.EXPANDED) return
        val edge = entry.presentation == Presentation.EDGE
        val bounds = cardBounds(host, entry, entry.presentation)
        if (entry.card != null) {
            host.move(requireNotNull(entry.card), bounds)
            return
        }
        entry.card = host.add(bounds, "Tekit floating card") {
            FloatingCompact(entry.label, entry.image, entry.appIcon, edge, restore = {
                perform {
                    restore(entry, host)
                }
            }, drag = gesture(entry, Gesture.CARD))
        }
    }

    private fun cardBounds(host: FloatingOverlay, entry: Entry, presentation: Presentation,
                           corner: FloatingCorner = entry.corner): FloatingBounds {
        val area = presentationArea(host)
        fun size(item: Entry, state: Presentation): Pair<Int, Int> =
            if (state == Presentation.EDGE) host.dp(36) to host.dp(58) else {
                compactSize(item.bounds.width, item.bounds.height - host.captionHeight(),
                    host.dp(232), host.dp(146))
            }
        val (w, h) = size(entry, presentation)
        val margin = if (presentation == Presentation.EDGE) 0 else host.dp(12)
        val base = area.anchored(corner, w, h, margin)
        val offset = entries.values.takeWhile { it !== entry }
            .filter { it.presentation != Presentation.EXPANDED && it.corner == corner }
            .sumOf { size(it, it.presentation).second + host.dp(14) }
        return base.offsetBy(0, if (corner.bottom) -offset else offset).fitInside(area)
    }

    private fun layoutCards(host: FloatingOverlay) {
        for (entry in entries.values) {
            if (entry.presentation != Presentation.EXPANDED) showCard(host, entry)
        }
    }


    private suspend fun minimize(entry: Entry, presentation: Presentation, liveAnimated: Boolean = false) {
        val host = overlay ?: return
        if (entry.presentation != Presentation.EXPANDED) return
        entry.corner = compactCorner(host, entry)
        entry.presentation = presentation
        entry.live?.unmount()
        drawingOrder.remove(entry)
        removeFrame(host, entry)
        updateFrames(host)
        refreshSnapshot(entry)
        if (!liveAnimated) animate(host, entry.bounds, cardBounds(host, entry, presentation), entry, shield = true)
        layoutCards(host)
        syncVisibility()
    }

    private fun compactCorner(host: FloatingOverlay, entry: Entry) = host.workArea().cornerAt(
        entry.bounds.left + entry.bounds.width / 2f, entry.bounds.top + entry.bounds.height / 2f,
    )

    private suspend fun restore(entry: Entry, host: FloatingOverlay) {
        if (entry.presentation == Presentation.EXPANDED) {
            raise(host, entry)
            return
        }
        entry.bounds = entry.bounds.fitInside(host.workArea())
        val existing = entry.live
        if (existing == null) entry.live = LiveFloatingWindow(host, daemon, scope)
        try {
            mount(host, entry)
            if (existing == null) {
                val taskId = checkNotNull(entry.live).open(entry.app)
                entries.remove(entry.key)
                entry.app = entry.app.copy(taskId = taskId)
                entry.key = taskId
                entries[taskId] = entry
            }
        } catch (failure: Exception) {
            entry.live?.dispose()
            entry.live = null
            throw failure
        }
        entry.presentation = Presentation.EXPANDED
        drawingOrder.add(entry)
        removeCard(host, entry)
        updateFrames(host)
        animatePresence(entry, entering = true)
        layoutCards(host)
        refreshSnapshot(entry)
    }

    private suspend fun close(entry: Entry) {
        val host = overlay ?: return
        val live = entry.live
        if (live != null) {
            if (entry.presentation == Presentation.EXPANDED) {
                animatePresence(entry, entering = false)
                delay(PRESENCE_MS)
            }
            try {
                live.close(dismiss = true)
            } catch (failure: Exception) {
                animatePresence(entry, entering = true)
                throw failure
            }
        } else entry.app.taskId?.let { daemon.taskRemove(it) }
        forget(host, entry)
        updateFrames(host)
        layoutCards(host)
    }

    private suspend fun maximize(entry: Entry) {
        val host = overlay ?: return
        host.hidePreview()
        entry.live?.close()
        forget(host, entry)
        updateFrames(host)
    }

    private suspend fun split(entry: Entry, side: DockSplitSide) {
        val app = entry.app
        maximize(entry)
        daemon.dockSplitStart(DockSplitStart(app, side))
    }

    suspend fun startSplit(app: DockSplitApp, side: DockSplitSide) = operations.withLock {
        val entry = entries.values.firstOrNull { it.matches(app) }
        if (entry == null) daemon.dockSplitStart(DockSplitStart(app, side)) else split(entry, side)
    }

    suspend fun pickSplit(app: DockSplitApp, dockTaskId: Int) = operations.withLock {
        val entry = entries.values.firstOrNull { it.matches(app) }
        val target = entry?.app ?: app
        if (entry != null) maximize(entry)
        daemon.dockSplitPick(DockSplitPick(target, dockTaskId))
    }

    private fun Entry.matches(target: DockSplitApp): Boolean =
        if (target.taskId != null) app.taskId == target.taskId else app.packageName == target.packageName

    private fun gesture(entry: Entry, kind: Gesture) = FloatingDrag(
        start = { pointer -> beginDrag(entry, kind, pointer) },
        move = ::moveDrag,
        finish = ::finishDrag,
        cancel = ::cancelDrag,
    )

    private fun beginDrag(entry: Entry, kind: Gesture, pointer: Offset): Boolean {
        val host = overlay ?: return false
        if (operations.isLocked || dragging != null || entries[entry.key] !== entry) return false
        settling?.cancel()
        val origin = if (kind == Gesture.CARD) cardBounds(host, entry, entry.presentation) else placement(host, entry).viewport
        val area = host.workArea()
        val zones = FloatingDropZones(area, host.dp(20), minOf(host.dp(220), area.height * 2 / 5),
            host.dp(32).toFloat(), (area.height * 0.19f).coerceIn(host.dp(92).toFloat(), host.dp(142).toFloat()),
            host.dp(86).toFloat())
        val drag = Drag(entry, kind, origin, area, presentationArea(host), pointer, entry.bounds, zones)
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
            drag.origin.fitInside(area).resizeInside(area, dx, dy, host.dp(250), host.dp(224))
        } else {
            drag.origin.offsetBy(dx, dy).fitInside(area)
        }
        if (drag.gesture == Gesture.MOVE) {
            val intent = drag.zones.intention(drag.downOnScreen, pointer, velocity)?.let {
                it.copy(progress = (it.progress * 24).toInt() / 24f)
            }
            if (!drag.previewShown || intent != drag.intent) {
                drag.intent = intent
                drag.previewShown = true
                paintDrag(drag)
            }
        } else if (drag.gesture == Gesture.CARD) {
            paintDrag(drag)
            return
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
        val moving = drag.gesture == Gesture.MOVE
        val image = when {
            moving -> null
            drag.entry.presentation == Presentation.EDGE -> drag.entry.appIcon
            else -> drag.entry.image
        }
        host.showPreview(FloatingOverlay.Preview(if (moving) drag.origin else drag.bounds, image,
            target = target, targetBounds = target?.let { dropBounds(host, drag, it) },
            targetProgress = intent?.progress ?: 0f, splitStrips = if (moving) listOf(drag.zones.start, drag.zones.end) else emptyList(),
            showWindow = !moving))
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
            if (target == FloatingDrop.COMPACT) cardBounds(host, drag.entry, Presentation.COMPACT, compactCorner(host, drag.entry))
            else drag.area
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
                    drag.zones.intention(drag.downOnScreen, drag.pointer, velocity)?.takeIf { it.armed }?.target
                } else null
                val side = target?.splitSide
                val animated = target != null && keyboardTop == null && animateDrop(host, drag, target, velocity)
                if (host.workArea() != area) {
                    restoreDrag(host, drag)
                    return@perform
                }
                if (side != null) {
                    split(entry, side)
                } else if (target == FloatingDrop.MAXIMIZE) {
                    maximize(entry)
                } else if (target == FloatingDrop.COMPACT) {
                    minimize(entry, Presentation.COMPACT, liveAnimated = animated)
                } else if (drag.gesture == Gesture.CARD) {
                    val area = host.workArea()
                    val prediction = velocity * 0.16f
                    entry.corner = area.cornerAt(drag.bounds.left + drag.bounds.width / 2f + prediction.x,
                        drag.bounds.top + drag.bounds.height / 2f + prediction.y)
                    val to = cardBounds(host, entry, entry.presentation)
                    animate(host, drag.bounds, to, entry)
                    layoutCards(host)
                } else if (drag.gesture == Gesture.MOVE) {
                    if (keyboardTop == null) {
                        val bringForward = drag.bounds != drag.origin
                        moving = settleMove(host, entry, area, velocity, bringForward)
                        if (!moving && bringForward) raise(host, entry)
                    }
                } else {
                    if (drag.bounds != drag.origin) {
                        entry.bounds = drag.bounds.offsetBy(0, drag.storedBounds.top - drag.origin.top).fitInside(area)
                        entry.fitResizedOrientation = true
                        if (keyboardTop == null) raise(host, entry)
                    }
                    position(host, entry)
                    updateFrames(host)
                }
            } finally {
                if (!moving && entries[entry.key] === entry && entry.presentation == Presentation.EXPANDED) {
                    position(host, entry)
                    updateFrames(host)
                }
                host.hidePreview()
            }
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
                if (entries[entry.key] === entry && entry.presentation == Presentation.EXPANDED && dragging?.entry !== entry) {
                    position(host, entry)
                    updateFrames(host, moving = dragging?.takeIf { it.gesture == Gesture.MOVE }?.entry)
                    windowsChanged()
                }
            }
        }
        return true
    }

    private suspend fun animateDrop(host: FloatingOverlay, drag: Drag, target: FloatingDrop, velocity: Offset): Boolean {
        val entry = drag.entry
        val live = entry.live ?: return false
        val from = placement(host, entry).viewport
        val to = dropBounds(host, drag, target)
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
                if (host.workArea() == drag.area) live.previewTransition(from.interpolate(to, value.coerceIn(0f, 1f)), scene)
            }
        }
        return true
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
        if (drag.gesture == Gesture.CARD) return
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

    private suspend fun animate(host: FloatingOverlay, from: FloatingBounds, to: FloatingBounds, entry: Entry,
                                shield: Boolean = false) {
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener { tick ->
                val bounds = from.interpolate(to, tick.animatedFraction)
                host.showPreview(FloatingOverlay.Preview(bounds, entry.image, shield))
            }
        }
        animation = animator
        animator.start()
        try {
            while (animator.isRunning) delay(16)
        } finally {
            animator.cancel()
            if (animation === animator) animation = null
        }
    }

    private suspend fun readSnapshot(entry: Entry, width: Int, contentHeight: Int): ImageBitmap? =
        withContext(Dispatchers.IO) {
            val taskId = entry.app.taskId ?: return@withContext null
            try {
                val descriptor = daemon.openTaskSnapshot(taskId) ?: return@withContext null
                val bitmap = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use(BitmapFactory::decodeStream)
                    ?: return@withContext null
                if (!snapshotMatchesTask(bitmap.width, bitmap.height, width, contentHeight)) {
                    bitmap.recycle()
                    return@withContext null
                }
                bitmap.asImageBitmap()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not load floating task snapshot $taskId", failure)
                null
            }
        }

    private fun refreshSnapshot(entry: Entry) {
        if (entry.snapshotJob?.isActive == true) return
        entry.snapshotJob = scope.launch {
            if (entry.appIcon == null) {
                entry.appIcon = withContext(Dispatchers.IO) {
                    runCatching {
                        runtime.appContext.packageManager.getApplicationIcon(entry.app.packageName)
                            .toBitmap(64, 64).asImageBitmap()
                    }.getOrNull()
                }
            }
            val width = entry.bounds.width
            val height = entry.bounds.height - (overlay?.captionHeight() ?: 0)
            val image = readSnapshot(entry, width, height)
            if (image != null || entry.image?.let { !snapshotMatchesTask(it.width, it.height, width, height) } == true) {
                entry.image = image
            }
            if (entry.presentation == Presentation.COMPACT && animation == null && dragging == null) {
                overlay?.let(::layoutCards)
            }
            dragging?.takeIf { it.entry === entry && it.gesture == Gesture.CARD }?.let(::paintDrag)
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

    private fun removeCard(host: FloatingOverlay, entry: Entry) {
        host.remove(entry.card)
        entry.card = null
    }

    private fun forget(host: FloatingOverlay, entry: Entry) {
        entry.live?.dispose()
        entry.live = null
        removeFrame(host, entry)
        removeCard(host, entry)
        drawingOrder.remove(entry)
        entries.remove(entry.key)
        entry.snapshotJob?.cancel()
        entry.image = null
        if (entries.isEmpty()) host.hidePreview()
    }

    private fun clear() {
        settling?.cancel()
        refresh?.cancel()
        animation?.cancel()
        dragging = null
        keyboardTop = null
        lastTouch = null
        imeEditor = null
        overlay?.let { host ->
            entries.values.toList().forEach { forget(host, it) }
            host.hidePreview()
        }
        drawingOrder.clear()
        entries.clear()
    }

    private companion object {
        const val TAG = "TekitFloatingWindows"
        const val PRESENCE_MS = 150L
        const val EDITOR_FOCUS_MS = 1_500L
    }
}
