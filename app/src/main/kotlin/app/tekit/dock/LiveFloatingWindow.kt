package app.tekit.dock

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Binder
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.tekit.DaemonClient
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.FloatingBounds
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

/** A task keeps its display while the host surface is hidden or replaced. */
internal class LiveFloatingWindow(
    private val overlay: FloatingOverlay,
    private val daemon: DaemonClient,
    private val scope: CoroutineScope,
) {
    private data class Output(val surface: Surface, val width: Int, val height: Int, val dpi: Int)

    private class Mount(var width: Int, var height: Int) {
        val ready = CompletableDeferred<Output>()
        var panel: FloatingOverlay.Panel? = null
        var producer: Surface? = null
    }

    private val owner = Binder()
    private val transport = Mutex()
    private var mount: Mount? = null
    private var output: Output? = null
    private var attached: Output? = null
    private var update: Job? = null
    private var taskId: Int? = null
    private var closing = false
    val view: View? get() = mount?.panel?.view

    fun mount(
        bounds: FloatingBounds,
        taskBounds: FloatingBounds,
        label: String,
        move: FloatingDrag,
        resize: FloatingDrag,
        actions: FloatingActions,
        onTouchFinished: () -> Unit,
    ) {
        if (mount != null) {
            move(bounds, taskBounds)
            return
        }
        val newMount = Mount(taskBounds.width, taskBounds.height - overlay.captionHeight())
        mount = newMount
        try {
            newMount.panel = overlay.add(bounds, "Tekit floating application") {
                val caption = with(LocalDensity.current) { overlay.captionHeight().toDp() }
                Column(Modifier.fillMaxSize().clip(FloatingWindowShape)) {
                    Box(Modifier.fillMaxWidth().height(caption)) { FloatingCaption(label, move, actions) }
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { context ->
                                TextureView(context).apply {
                                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                                            if (mount !== newMount) return
                                            newMount.producer = Surface(texture)
                                            publishOutput(newMount, context.resources.displayMetrics.densityDpi)
                                        }

                                        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

                                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                            if (mount === newMount) {
                                                output = null
                                                scheduleOutput()
                                            }
                                            newMount.producer?.release()
                                            newMount.producer = null
                                            return true
                                        }

                                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                                    }
                                    setOnTouchListener { view, event ->
                                        val target = attached
                                        if (!closing && taskId != null && target != null && output == target) {
                                            forwardTouch(view, event, target)
                                            if (event.actionMasked == MotionEvent.ACTION_UP) onTouchFinished()
                                        }
                                        true
                                    }
                                }
                            },
                        )
                        Box(Modifier.align(Alignment.BottomEnd).padding(7.dp).size(38.dp)) {
                            FloatingGrip(resize)
                        }
                    }
                }
            }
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

    fun setVisible(visible: Boolean) {
        mount?.panel?.view?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    fun move(bounds: FloatingBounds, taskBounds: FloatingBounds) {
        val current = mount ?: return
        val panel = current.panel ?: return
        overlay.move(panel, bounds)
        val height = taskBounds.height - overlay.captionHeight()
        if (current.width != taskBounds.width || current.height != height) {
            current.width = taskBounds.width
            current.height = height
            publishOutput(current, panel.view.resources.displayMetrics.densityDpi)
        }
    }

    private fun publishOutput(current: Mount, dpi: Int) {
        val surface = current.producer ?: return
        if (current.width <= 0 || current.height <= 0) return
        val next = Output(surface, current.width, current.height, dpi)
        output = next
        current.ready.complete(next)
        scheduleOutput()
    }

    private fun forwardTouch(view: View, event: MotionEvent, target: Output) {
        if (view.width == target.width && view.height == target.height) {
            daemon.forwardLiveFloatTouch(owner, event)
            return
        }
        if (view.width <= 0 || view.height <= 0) return
        val scaled = MotionEvent.obtain(event)
        try {
            val matrix = Matrix().apply {
                setScale(target.width.toFloat() / view.width, target.height.toFloat() / view.height)
            }
            scaled.transform(matrix)
            daemon.forwardLiveFloatTouch(owner, scaled)
        } finally {
            scaled.recycle()
        }
    }

    fun unmount() {
        val current = mount ?: return
        mount = null
        output = null
        overlay.remove(current.panel)
        scheduleOutput()
    }

    suspend fun close(dismiss: Boolean = false) {
        transport.withLock {
            if (taskId == null) return@withLock
            closing = true
            try {
                if (dismiss) daemon.dismissFloatingDisplay(owner) else daemon.closeLiveFloat(owner)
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
                        if (attached == next) break
                        daemon.configureFloatingDisplay(owner, next?.surface, next?.width ?: 0, next?.height ?: 0,
                            next?.dpi ?: 0)
                        attached = next
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Could not update the floating display surface", failure)
            }
        }
    }

    private companion object { const val TAG = "TekitLiveFloatingWindow" }
}
