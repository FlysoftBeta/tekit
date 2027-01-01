package app.tekit.dock

import android.os.Binder
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

    private class Mount {
        val ready = CompletableDeferred<Output>()
        var panel: FloatingOverlay.Panel? = null
    }

    private val owner = Binder()
    private val transport = Mutex()
    private var mount: Mount? = null
    private var output: Output? = null
    private var attached: Output? = null
    private var update: Job? = null
    private var taskId: Int? = null
    private var closing = false

    fun mount(
        bounds: FloatingBounds,
        resize: FloatingDrag,
        onTouchFinished: () -> Unit,
    ) {
        val existing = mount
        if (existing != null) {
            existing.panel?.let { overlay.move(it, bounds) }
            return
        }
        val newMount = Mount()
        mount = newMount
        try {
            newMount.panel = overlay.add(bounds, "Tekit floating application") {
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            SurfaceView(context).apply {
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) = Unit

                                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                        if (mount !== newMount || width <= 0 || height <= 0) return
                                        val next = Output(holder.surface, width, height,
                                            context.resources.displayMetrics.densityDpi)
                                        output = next
                                        newMount.ready.complete(next)
                                        scheduleOutput()
                                    }

                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        if (mount === newMount) {
                                            output = null
                                            scheduleOutput()
                                        }
                                    }
                                })
                                setOnTouchListener { _, event ->
                                    if (!closing && taskId != null && output != null && output == attached) {
                                        daemon.forwardLiveFloatTouch(owner, event)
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

    fun move(bounds: FloatingBounds) {
        mount?.panel?.let { overlay.move(it, bounds) }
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
