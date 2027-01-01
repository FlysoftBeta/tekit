package app.tekit.dock

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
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
        var chrome: FloatingOverlay.Panel? = null
        var frame: FloatingOverlay.Panel? = null
        var frameStyle by mutableStateOf<FloatingOverlay.Frame?>(null)
        var card: FloatingOverlay.Panel? = null
    }

    private class Drag(
        val entry: Entry,
        val gesture: Gesture,
        val origin: FloatingBounds,
        val area: FloatingBounds,
        val downOnScreen: Offset,
    ) {
        var bounds = origin
        var target: FloatingDrop? = null
    }

    private val daemon get() = runtime.daemonClient
    private val entries = linkedMapOf<Int, Entry>()
    private var draftKey = -1
    private val operations = Mutex()
    private var service: TekitAccessibilityService? = null
    private var overlay: FloatingOverlay? = null
    private val drawingOrder = mutableListOf<Entry>()
    private var dragging: Drag? = null
    private var animation: ValueAnimator? = null
    private var refresh: Job? = null
    private var dockOwner: Any? = null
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
            if (operations.isLocked || dragging != null || animation != null) return@launch
            val host = overlay ?: return@launch
            val area = host.workArea()
            for (entry in drawingOrder) {
                val bounds = entry.bounds.fitInside(area)
                if (entry.bounds != bounds) {
                    entry.bounds = bounds
                    position(host, entry)
                }
            }
            updateFrames(host)
            layoutCards(host)
            syncVisibility()
            if (entries.values.none { it.live != null }) return@launch
            try {
                val alive = daemon.call(Methods.DockDisplayTasks, Unit).associateBy { it.taskId }
                if (operations.isLocked || dragging != null) return@launch
                for (entry in entries.values.toList()) {
                    if (entry.live == null) continue
                    val task = alive[entry.app.taskId]
                    if (task == null) {
                        forget(host, entry)
                    } else if (entry.fitResizedOrientation && entry.presentation == Presentation.EXPANDED) {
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
        for (entry in entries.values) {
            entry.live?.setVisible(visible)
            entry.chrome?.view?.visibility = visibility
            entry.frame?.view?.visibility = visibility
            entry.card?.view?.visibility = visibility
        }
    }

    private fun mount(host: FloatingOverlay, entry: Entry) {
        val live = checkNotNull(entry.live)
        live.mount(contentBounds(host, entry), gesture(entry, Gesture.RESIZE), onTouchFinished = {
            if (drawingOrder.lastOrNull() !== entry && !operations.isLocked && dragging == null) {
                scope.launch {
                    yield()
                    if (!operations.isLocked && dragging == null) raise(host, entry)
                }
            }
        })
        if (entry.chrome == null) {
            entry.chrome = host.add(captionBounds(host, entry), "Tekit floating title") {
                FloatingCaption(entry.label, gesture(entry, Gesture.MOVE), FloatingActions(
                    maximize = { perform { maximize(entry) } },
                    compact = { perform { minimize(entry, Presentation.COMPACT) } },
                    minimize = { perform { minimize(entry, Presentation.EDGE) } },
                    close = { perform { close(entry) } },
                ))
            }
        }
    }

    private fun captionBounds(host: FloatingOverlay, entry: Entry): FloatingBounds =
        entry.bounds.copy(bottom = entry.bounds.top + host.captionHeight())

    private fun contentBounds(host: FloatingOverlay, entry: Entry): FloatingBounds =
        entry.bounds.copy(top = captionBounds(host, entry).bottom)

    private fun position(host: FloatingOverlay, entry: Entry) {
        entry.live?.move(contentBounds(host, entry))
        entry.chrome?.let { host.move(it, captionBounds(host, entry)) }
    }

    private fun removeChrome(host: FloatingOverlay, entry: Entry) {
        host.remove(entry.chrome)
        entry.chrome = null
    }

    private fun raise(host: FloatingOverlay, entry: Entry) {
        if (entry !in drawingOrder || drawingOrder.lastOrNull() === entry) return
        entry.live?.unmount()
        removeChrome(host, entry)
        drawingOrder.remove(entry)
        drawingOrder.add(entry)
        mount(host, entry)
        updateFrames(host)
    }

    private fun updateFrames(host: FloatingOverlay) {
        val area = host.workArea()
        val pad = host.shadowPadding()
        for ((index, entry) in drawingOrder.withIndex()) {
            val bounds = entry.bounds
            val outer = FloatingBounds(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad)
            val shadow = area.contains(outer)
            val panel = if (shadow) outer else bounds
            val occlusion = drawingOrder.drop(index + 1).map(Entry::bounds)
            val visible = panel.visiblePieces(occlusion)
            if (visible.isEmpty()) {
                removeFrame(host, entry)
                continue
            }
            entry.frameStyle = FloatingOverlay.Frame(bounds, visible, shadow)
            val previous = entry.frame
            if (previous == null) {
                entry.frame = host.add(panel, "Tekit floating frame", touchable = false) {
                    FloatingFrame { entry.frameStyle }
                }
            } else {
                host.move(previous, panel)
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

    private fun cardBounds(host: FloatingOverlay, entry: Entry, presentation: Presentation): FloatingBounds {
        val area = host.workArea()
        fun size(item: Entry, state: Presentation): Pair<Int, Int> =
            if (state == Presentation.EDGE) host.dp(36) to host.dp(58) else {
                compactSize(item.bounds.width, item.bounds.height - host.captionHeight(),
                    host.dp(232), host.dp(146))
            }
        val (w, h) = size(entry, presentation)
        val margin = if (presentation == Presentation.EDGE) 0 else host.dp(12)
        val base = area.anchored(entry.corner, w, h, margin)
        val offset = entries.values.takeWhile { it !== entry }
            .filter { it.presentation != Presentation.EXPANDED && it.corner == entry.corner }
            .sumOf { size(it, it.presentation).second + host.dp(14) }
        return base.offsetBy(0, if (entry.corner.bottom) -offset else offset).fitInside(area)
    }

    private fun layoutCards(host: FloatingOverlay) {
        for (entry in entries.values) {
            if (entry.presentation != Presentation.EXPANDED) showCard(host, entry)
        }
    }


    private suspend fun minimize(entry: Entry, presentation: Presentation, from: FloatingBounds = entry.bounds) {
        val host = overlay ?: return
        if (entry.presentation != Presentation.EXPANDED) return
        entry.corner = host.workArea().cornerAt(entry.bounds.left + entry.bounds.width / 2f,
            entry.bounds.top + entry.bounds.height / 2f)
        entry.presentation = presentation
        entry.live?.unmount()
        removeChrome(host, entry)
        drawingOrder.remove(entry)
        removeFrame(host, entry)
        updateFrames(host)
        refreshSnapshot(entry)
        animate(host, from, cardBounds(host, entry, presentation), entry, shield = true)
        layoutCards(host)
        syncVisibility()
    }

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
            removeChrome(host, entry)
            throw failure
        }
        entry.presentation = Presentation.EXPANDED
        drawingOrder.add(entry)
        removeCard(host, entry)
        updateFrames(host)
        layoutCards(host)
        refreshSnapshot(entry)
    }

    private suspend fun close(entry: Entry) {
        val host = overlay ?: return
        val live = entry.live
        if (live != null) live.close(dismiss = true)
        else entry.app.taskId?.let { daemon.taskRemove(it) }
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
        val origin = if (kind == Gesture.CARD) cardBounds(host, entry, entry.presentation) else entry.bounds
        val drag = Drag(entry, kind, origin, host.workArea(), pointer)
        host.releasePreview()
        dragging = drag
        if (kind != Gesture.CARD) refreshSnapshot(entry)
        return true
    }

    private fun moveDrag(pointer: Offset) {
        val host = overlay ?: return
        val drag = dragging ?: return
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
            drag.target = if (host.dp(32) < delta.getDistance()) {
                floatingDrop(pointer.x, pointer.y, area, strip = host.dp(20))
            } else null
        }
        paintDrag(drag)
    }

    private fun paintDrag(drag: Drag) {
        val host = overlay ?: return
        val target = drag.target
        val side = target?.splitSide
        val dropBounds = if (side != null) {
            val area = host.workArea()
            val start = side == DockSplitSide.START
            if (area.width >= area.height) {
                if (start) area.copy(right = area.left + area.width / 2) else area.copy(left = area.left + area.width / 2)
            } else {
                if (start) area.copy(bottom = area.top + area.height / 2) else area.copy(top = area.top + area.height / 2)
            }
        } else when (target) {
            FloatingDrop.MAXIMIZE -> drag.area
            FloatingDrop.COMPACT -> cardBounds(host, drag.entry, Presentation.COMPACT)
            else -> null
        }
        val image = when {
            drag.gesture != Gesture.CARD -> previewSnapshot(drag, host.captionHeight())
            drag.entry.presentation == Presentation.EDGE -> drag.entry.appIcon
            else -> drag.entry.image
        }
        val caption = if (drag.gesture == Gesture.CARD) null
            else FloatingOverlay.PreviewCaption(drag.entry.label, host.captionHeight())
        host.showPreview(FloatingOverlay.Preview(drag.bounds, image, target = target,
            targetBounds = dropBounds, caption = caption))
    }

    private fun previewSnapshot(drag: Drag, captionHeight: Int): ImageBitmap? = drag.entry.image?.takeIf { snapshot ->
        snapshotMatchesTask(snapshot.width, snapshot.height, drag.origin.width, drag.origin.height - captionHeight)
    }

    private fun finishDrag(velocity: Offset) {
        val drag = dragging ?: return
        dragging = null
        val host = overlay ?: return
        val entry = drag.entry
        perform {
            try {
                if (host.workArea() != drag.area) return@perform
                val target = drag.target
                val side = target?.splitSide
                if (side != null) {
                    split(entry, side)
                } else if (target == FloatingDrop.MAXIMIZE) {
                    maximize(entry)
                } else if (target == FloatingDrop.COMPACT) {
                    minimize(entry, Presentation.COMPACT, drag.bounds)
                } else if (drag.gesture == Gesture.CARD) {
                    val area = host.workArea()
                    val prediction = velocity * 0.16f
                    entry.corner = area.cornerAt(drag.bounds.left + drag.bounds.width / 2f + prediction.x,
                        drag.bounds.top + drag.bounds.height / 2f + prediction.y)
                    val to = cardBounds(host, entry, entry.presentation)
                    animate(host, drag.bounds, to, entry)
                    layoutCards(host)
                } else if (drag.bounds != drag.origin) {
                    entry.bounds = drag.bounds
                    entry.fitResizedOrientation = drag.gesture == Gesture.RESIZE
                    position(host, entry)
                    raise(host, entry)
                    updateFrames(host)
                }
            } finally {
                host.hidePreview()
            }
        }
    }

    private fun cancelDrag() {
        dragging = null
        overlay?.hidePreview()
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
            dragging?.takeIf { it.entry === entry }?.let(::paintDrag)
        }
    }

    private fun perform(action: suspend () -> Unit) {
        if (operations.isLocked) return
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
        removeChrome(host, entry)
        removeFrame(host, entry)
        removeCard(host, entry)
        drawingOrder.remove(entry)
        entries.remove(entry.key)
        entry.snapshotJob?.cancel()
        entry.image = null
        if (entries.isEmpty()) host.releasePreview()
    }

    private fun clear() {
        refresh?.cancel()
        animation?.cancel()
        dragging = null
        overlay?.let { host ->
            entries.values.toList().forEach { forget(host, it) }
            host.releasePreview()
        }
        drawingOrder.clear()
        entries.clear()
    }

    private companion object { const val TAG = "TekitFloatingWindows" }
}
