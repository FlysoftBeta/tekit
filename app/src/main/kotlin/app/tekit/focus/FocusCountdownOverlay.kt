package app.tekit.focus

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.tekit.dock.FloatingOverlay
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal class FocusCountdownOverlay(private val service: AccessibilityService) {
    private val windows get() = service.getSystemService(WindowManager::class.java)
    private var owner: FloatingOverlay.OverlayOwner? = null
    private var view: ComposeView? = null
    private var lease by mutableStateOf<FocusLease?>(null)

    fun show(current: FocusLease) {
        lease = current
        if (view != null) return
        val lifecycle = FloatingOverlay.OverlayOwner()
        val layer = ComposeView(service).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setViewTreeLifecycleOwner(lifecycle)
            setViewTreeSavedStateRegistryOwner(lifecycle)
            setContent {
                val active = lease ?: return@setContent
                val now by produceState(SystemClock.elapsedRealtime(), active) {
                    while (true) {
                        value = SystemClock.elapsedRealtime()
                        val left = active.deadline - value
                        if (left <= 0) break
                        delay((left - 1) % 1_000 + 1)
                    }
                }
                TekitTheme { FocusCountdown(active, now) }
            }
        }
        val margin = (16 * service.resources.displayMetrics.density).roundToInt()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.RIGHT
            x = margin
            y = margin
            setTitle("Tekit focus countdown")
        }
        try {
            windows.addView(layer, params)
            owner = lifecycle
            view = layer
        } catch (failure: RuntimeException) {
            lifecycle.destroy()
            layer.disposeComposition()
            Log.w("TekitFocus", "Could not show the focus countdown", failure)
        }
    }

    fun hide() {
        lease = null
        val layer = view ?: return
        owner?.destroy()
        layer.disposeComposition()
        runCatching { windows.removeViewImmediate(layer) }
            .onFailure { Log.w("TekitFocus", "Could not remove the focus countdown", it) }
        owner = null
        view = null
    }
}
