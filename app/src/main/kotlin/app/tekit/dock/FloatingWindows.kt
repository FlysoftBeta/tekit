package app.tekit.dock

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.drawable.toBitmap
import android.view.animation.DecelerateInterpolator
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.TekitAccessibilityService
import app.tekit.protocol.DockFloatOpen
import app.tekit.protocol.DockFloatResize
import app.tekit.protocol.DockFloatingTask
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.DockSplitStart
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FreeformAvailability
import app.tekit.protocol.Methods
import app.tekit.protocol.TaskParams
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
import kotlin.math.roundToInt

/** Controls for tasks opened through Dock. Android owns the task, this controller owns its UI. */
internal class FloatingWindows(private val runtime: ProductRuntime, private val scope: CoroutineScope) {
    private enum class Presentation { EXPANDED, COMPACT, EDGE }
    private enum class Gesture { MOVE, RESIZE, CARD }

    private class Entry(val app: DockSplitApp, val label: String, var bounds: FloatingBounds) {
        val taskId = requireNotNull(app.taskId)
        var image by mutableStateOf<ImageBitmap?>(null)
        var appIcon by mutableStateOf<ImageBitmap?>(null)
        var snapshotJob: Job? = null
        var corner = FloatingCorner.BOTTOM_RIGHT
        var presentation = Presentation.EXPANDED
        var edgeToggle = false
        var chrome: FloatingOverlay.Panel? = null
        var grip: FloatingOverlay.Panel? = null
        var card: FloatingOverlay.Panel? = null
    }

    private class Drag(val entry: Entry, val gesture: Gesture, val origin: FloatingBounds, val pointer: Offset) {
        var delta = Offset.Zero
        var bounds = origin
        var split: DockSplitSide? = null
    }

    private val daemon get() = runtime.daemonClient
    private val entries = linkedMapOf<Int, Entry>()
    private val operations = Mutex()
    private var service: TekitAccessibilityService? = null
    private var overlay: FloatingOverlay? = null
    private var dragging: Drag? = null
    private var animation: ValueAnimator? = null
    private var refresh: Job? = null
    private val listener = ProductRuntime.Listener { snapshot ->
        if (!snapshot.daemonConnected || snapshot.state.notHydrated || snapshot.freeform != FreeformAvailability.READY) {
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
        val expanded = entries.values.filter { it.presentation == Presentation.EXPANDED }.map(Entry::taskId)
        clear()
        overlay?.close()
        overlay = null
        service = null
        scope.launch {
            for (taskId in expanded) {
                try {
                    daemon.call(Methods.DockFloatFullscreen, TaskParams(taskId))
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Log.w(TAG, "could not return task $taskId to full screen", failure)
                }
            }
        }
    }

    suspend fun open(app: DockSplitApp, label: String) = withContext(NonCancellable) {
        operations.withLock {
            val host = checkNotNull(overlay) { runtime.appContext.getString(R.string.floating_overlay_off) }
            check(runtime.snapshot.freeform == FreeformAvailability.READY && runtime.snapshot.daemonConnected) {
                runtime.appContext.getString(R.string.floating_unavailable)
            }
            val old = entries.values.firstOrNull {
                if (app.taskId != null) it.taskId == app.taskId else it.app.packageName == app.packageName
            }
            if (old != null) {
                restore(old, host)
                return@withLock
            }
            val area = host.workArea()
            val bounds = area.centered(area.width * 58 / 100, area.height * 68 / 100)
            shield(host, bounds, label, null)
            try {
                val task = daemon.call(Methods.DockFloatOpen, DockFloatOpen(app, bounds))
                val entry = Entry(DockSplitApp(app.packageName, task.taskId), label, task.bounds)
                entries[task.taskId] = entry
                try {
                    showExpanded(host, entry)
                    settle(entry.bounds)
                    refreshSnapshot(entry)
                } catch (failure: Exception) {
                    forget(host, entry)
                    try {
                        daemon.call(Methods.DockFloatFullscreen, TaskParams(entry.taskId))
                    } catch (restore: Exception) {
                        failure.addSuppressed(restore)
                    }
                    throw failure
                }
            } finally {
                host.hidePreview()
            }
        }
    }

    fun windowsChanged() {
        if (entries.isEmpty() || refresh?.isActive == true) return
        refresh = scope.launch {
            delay(75)
            if (operations.isLocked || dragging != null || animation != null) return@launch
            val host = overlay ?: return@launch
            val locked = service?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
            for (entry in entries.values.toList()) {
                if (locked) {
                    removePanels(host, entry)
                    continue
                }
                if (entry.presentation != Presentation.EXPANDED) {
                    if (entry.card == null) showCard(host, entry)
                    continue
                }
                try {
                    val current = daemon.call(Methods.DockFloatCurrent, TaskParams(entry.taskId))
                    if (operations.isLocked || dragging != null || entries[entry.taskId] !== entry) return@launch
                    if (current == null) {
                        forget(host, entry)
                    } else {
                        updateExpanded(host, entry, current)
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Log.w(TAG, "could not read floating task ${entry.taskId}", failure)
                }
            }
        }
    }

    private fun updateExpanded(host: FloatingOverlay, entry: Entry, task: DockFloatingTask) {
        entry.bounds = task.bounds
        if (task.visible) showExpanded(host, entry) else removePanels(host, entry)
    }

    private fun showExpanded(host: FloatingOverlay, entry: Entry) {
        val bounds = entry.bounds
        val display = host.display()
        val captionHeight = host.dp(32) + 2 * host.dp(5)
        val visibleCaption = FloatingBounds(
            bounds.left.coerceAtLeast(0), bounds.top.coerceAtLeast(0), bounds.right.coerceAtMost(display.right),
            (bounds.top + captionHeight).coerceAtMost(display.bottom),
        )
        if (visibleCaption.width <= 0 || visibleCaption.height <= 0) return
        val grip = host.dp(38)
        val margin = host.dp(7)
        val resize = FloatingBounds(bounds.right - margin - grip, bounds.bottom - margin - grip,
            bounds.right - margin, bounds.bottom - margin).fitInside(host.workArea())
        if (entry.chrome == null) {
            entry.chrome = host.add(visibleCaption, "Tekit floating title") {
                FloatingCaption(entry.label, gesture(entry, Gesture.MOVE), FloatingActions(
                    compact = { perform { minimize(entry, Presentation.COMPACT) } },
                    minimize = { perform { minimize(entry, Presentation.EDGE) } },
                    split = { perform { split(entry, DockSplitSide.START) } },
                    fullscreen = { perform { fullscreen(entry) } },
                ))
            }
        } else {
            host.move(requireNotNull(entry.chrome), visibleCaption)
        }
        if (entry.grip == null) {
            entry.grip = host.add(resize, "Tekit floating resize") { FloatingGrip(gesture(entry, Gesture.RESIZE)) }
        } else {
            host.move(requireNotNull(entry.grip), resize)
        }
        if (entry.edgeToggle) showCard(host, entry)
    }

    private fun showCard(host: FloatingOverlay, entry: Entry) {
        val edge = entry.presentation != Presentation.COMPACT
        val bounds = cardBounds(host, entry, if (edge) Presentation.EDGE else Presentation.COMPACT)
        if (entry.card != null) {
            host.move(requireNotNull(entry.card), bounds)
            return
        }
        entry.card = host.add(bounds, "Tekit floating card") {
            FloatingCompact(entry.label, entry.image, entry.appIcon, edge, restore = {
                perform {
                    if (entry.presentation == Presentation.EXPANDED) {
                        minimize(entry, Presentation.EDGE)
                    } else {
                        restore(entry, host)
                    }
                }
            }, drag = gesture(entry, Gesture.CARD))
        }
    }

    private fun cardBounds(host: FloatingOverlay, entry: Entry, presentation: Presentation): FloatingBounds {
        val area = host.workArea()
        return if (presentation == Presentation.EDGE) {
            area.anchored(entry.corner, host.dp(33), host.dp(60), 0)
        } else {
            area.anchored(entry.corner, host.dp(178), host.dp(108), host.dp(12))
        }
    }

    private suspend fun minimize(entry: Entry, presentation: Presentation) {
        val host = overlay ?: return
        if (entry.presentation != Presentation.EXPANDED) return
        entry.corner = host.workArea().cornerAt(entry.bounds.left + entry.bounds.width / 2f,
            entry.bounds.top + entry.bounds.height / 2f)
        val from = entry.bounds
        host.showPreview(FloatingOverlay.Preview(from, entry.image, entry.label, shield = true))
        try {
            daemon.call(Methods.DockFloatMinimize, TaskParams(entry.taskId))
            if (presentation == Presentation.EDGE) entry.edgeToggle = true
            entry.presentation = presentation
            removePanels(host, entry)
            refreshSnapshot(entry)
            animate(host, from, cardBounds(host, entry, presentation), entry, shield = true)
            showCard(host, entry)
        } finally {
            host.hidePreview()
        }
    }

    private suspend fun restore(entry: Entry, host: FloatingOverlay) {
        val bounds = entry.bounds.fitInside(host.workArea())
        val from = if (entry.presentation == Presentation.EXPANDED) entry.bounds else cardBounds(host, entry, entry.presentation)
        shield(host, from, entry.label, entry.image)
        try {
            val task = daemon.call(Methods.DockFloatOpen, DockFloatOpen(entry.app, bounds))
            entry.bounds = task.bounds
            animate(host, from, entry.bounds, entry, shield = true)
            entry.presentation = Presentation.EXPANDED
            removePanels(host, entry)
            showExpanded(host, entry)
            settle(entry.bounds)
        } finally {
            host.hidePreview()
        }
    }

    private suspend fun fullscreen(entry: Entry) {
        val host = overlay ?: return
        shield(host, entry.bounds, entry.label, entry.image)
        try {
            daemon.call(Methods.DockFloatFullscreen, TaskParams(entry.taskId))
            forget(host, entry)
        } finally {
            host.hidePreview()
        }
    }

    private suspend fun split(entry: Entry, side: DockSplitSide) {
        val host = overlay ?: return
        shield(host, entry.bounds, entry.label, entry.image)
        try {
            daemon.dockSplitStart(DockSplitStart(entry.app, side))
            forget(host, entry)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            try {
                val task = daemon.call(Methods.DockFloatOpen, DockFloatOpen(entry.app, entry.bounds))
                updateExpanded(host, entry, task)
            } catch (restore: Exception) {
                failure.addSuppressed(restore)
                forget(host, entry)
            }
            throw failure
        } finally {
            host.hidePreview()
        }
    }

    private fun gesture(entry: Entry, kind: Gesture) = FloatingDrag(
        start = { pointer -> beginDrag(entry, kind, pointer) },
        move = ::moveDrag,
        finish = ::finishDrag,
        cancel = ::cancelDrag,
    )

    private fun beginDrag(entry: Entry, kind: Gesture, pointer: Offset) {
        val host = overlay ?: return
        if (operations.isLocked || dragging != null || entries[entry.taskId] !== entry) return
        val origin = if (kind == Gesture.CARD) cardBounds(host, entry, entry.presentation) else entry.bounds
        val drag = Drag(entry, kind, origin, pointer)
        dragging = drag
        if (kind != Gesture.CARD) {
            if (entry.image == null) refreshSnapshot(entry)
        }
    }

    private fun moveDrag(delta: Offset) {
        val host = overlay ?: return
        val drag = dragging ?: return
        drag.delta += delta
        val dx = drag.delta.x.roundToInt()
        val dy = drag.delta.y.roundToInt()
        val area = host.workArea()
        drag.bounds = if (drag.gesture == Gesture.RESIZE) {
            drag.origin.fitInside(area).resizeInside(area, dx, dy, host.dp(250), host.dp(224))
        } else {
            drag.origin.offsetBy(dx, dy).fitInside(area)
        }
        if (drag.gesture == Gesture.MOVE && host.dp(32) < drag.delta.getDistance()) {
            drag.split = splitTarget(drag.origin.left + drag.pointer.x + dx,
                drag.origin.top + drag.pointer.y + dy, area, includeCenter = false)
        }
        paintDrag(drag)
    }

    private fun paintDrag(drag: Drag) {
        val host = overlay ?: return
        var bounds = drag.bounds
        val side = drag.split
        if (side != null) {
            val area = host.workArea()
            val start = side == DockSplitSide.START
            bounds = if (area.width >= area.height) {
                if (start) area.copy(right = area.left + area.width / 2) else area.copy(left = area.left + area.width / 2)
            } else {
                if (start) area.copy(bottom = area.top + area.height / 2) else area.copy(top = area.top + area.height / 2)
            }
        }
        host.showPreview(FloatingOverlay.Preview(bounds, drag.entry.image, drag.entry.label, split = side))
    }

    private fun finishDrag(velocity: Offset) {
        val drag = dragging ?: return
        dragging = null
        val host = overlay ?: return
        val entry = drag.entry
        perform {
            try {
                val target = drag.split
                if (target != null) {
                    split(entry, target)
                } else if (drag.gesture == Gesture.CARD) {
                    val area = host.workArea()
                    val prediction = velocity * 0.16f
                    entry.corner = area.cornerAt(drag.bounds.left + drag.bounds.width / 2f + prediction.x,
                        drag.bounds.top + drag.bounds.height / 2f + prediction.y)
                    val to = cardBounds(host, entry, entry.presentation)
                    animate(host, drag.bounds, to, entry)
                    showCard(host, entry)
                } else if (drag.bounds != drag.origin) {
                    val task = daemon.call(Methods.DockFloatResize, DockFloatResize(entry.taskId, drag.bounds))
                    updateExpanded(host, entry, task)
                    settle(entry.bounds)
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

    private suspend fun shield(host: FloatingOverlay, bounds: FloatingBounds, label: String, image: ImageBitmap?) {
        host.showPreview(FloatingOverlay.Preview(bounds, image, label, shield = true))
        delay(64)
    }

    private suspend fun settle(bounds: FloatingBounds) {
        repeat(12) {
            delay(32)
            val matched = service?.windows?.any { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@any false
                val actual = Rect().also(window::getBoundsInScreen)
                actual.left == bounds.left && actual.top == bounds.top &&
                    actual.right == bounds.right && actual.bottom == bounds.bottom
            } == true
            if (matched) {
                delay(48)
                return
            }
        }
    }

    private suspend fun animate(host: FloatingOverlay, from: FloatingBounds, to: FloatingBounds, entry: Entry,
                                shield: Boolean = false) {
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener { tick ->
                val bounds = from.interpolate(to, tick.animatedFraction)
                host.showPreview(FloatingOverlay.Preview(bounds, entry.image, entry.label, shield))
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

    private suspend fun readSnapshot(entry: Entry): ImageBitmap? = withContext(Dispatchers.IO) {
        try {
            val descriptor = daemon.openTaskSnapshot(entry.taskId) ?: return@withContext null
            val bitmap = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })
            } ?: return@withContext null
            // The top of a task snapshot can contain the native freeform caption.
            val trim = (bitmap.height / 5).coerceAtMost(bitmap.height - 1)
            val content = Bitmap.createBitmap(bitmap, 0, trim, bitmap.width, bitmap.height - trim)
            if (content !== bitmap) bitmap.recycle()
            content.asImageBitmap()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.w(TAG, "could not load floating task snapshot ${entry.taskId}", failure)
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
            readSnapshot(entry)?.let { entry.image = it }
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
                }
            }
        }
    }

    private fun removePanels(host: FloatingOverlay, entry: Entry) {
        host.remove(entry.chrome)
        host.remove(entry.grip)
        host.remove(entry.card)
        entry.chrome = null
        entry.grip = null
        entry.card = null
    }

    private fun forget(host: FloatingOverlay, entry: Entry) {
        removePanels(host, entry)
        entries.remove(entry.taskId)
        entry.snapshotJob?.cancel()
        entry.image = null
    }

    private fun clear() {
        refresh?.cancel()
        animation?.cancel()
        dragging = null
        entries.values.forEach { it.snapshotJob?.cancel() }
        overlay?.let { host ->
            entries.values.forEach { removePanels(host, it) }
            host.hidePreview()
        }
        entries.clear()
    }

    private companion object { const val TAG = "TekitFloatingWindows" }
}
