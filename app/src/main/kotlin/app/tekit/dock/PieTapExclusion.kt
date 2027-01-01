package app.tekit.dock

import android.graphics.Rect
import android.os.IBinder
import android.os.IInterface
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver

/** Registers a host panel with Pie's task tap detector, as ActivityView does for embedded tasks. */
internal class PieTapExclusion(private val view: View, private val publish: (IBinder, IBinder, Rect) -> Boolean,
                               private val touchBounds: Rect?) :
    ViewTreeObserver.OnPreDrawListener {
    private val position = IntArray(2)
    private val registered = Rect()
    private var failed = false

    init {
        view.viewTreeObserver.addOnPreDrawListener(this)
    }

    override fun onPreDraw(): Boolean {
        if (view.isShown) {
            view.getLocationOnScreen(position)
            val local = touchBounds
            if (local == null) update(position[0], position[1], view.width, view.height)
            else update(position[0] + local.left, position[1] + local.top, local.width(), local.height())
        }
        return true
    }

    fun clear() = update(0, 0, 0, 0)

    fun close() {
        view.viewTreeObserver.removeOnPreDrawListener(this)
        clear()
    }

    private fun update(left: Int, top: Int, width: Int, height: Int) {
        if (failed || !view.isAttachedToWindow ||
            registered.left == left && registered.top == top &&
            registered.width() == width && registered.height() == height) return
        try {
            val window = view.windowToken ?: return
            val session = sessionGetter.getOrThrow().invoke(view) as? IInterface ?: return
            val region = Rect(left, top, left + width, top + height)
            if (publish(session.asBinder(), window, region)) registered.set(region)
        } catch (failure: Exception) {
            failed = true
            Log.w("TekitFloatingWindows", "Could not register the floating task's touch region", failure)
        }
    }

    private companion object {
        val sessionGetter by lazy {
            runCatching {
                View::class.java.getDeclaredMethod("getWindowSession").apply { isAccessible = true }
            }
        }
    }
}
