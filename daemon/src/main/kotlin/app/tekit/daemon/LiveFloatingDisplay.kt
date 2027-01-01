package app.tekit.daemon

import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import app.tekit.protocol.FloatingDisplayProjection
import app.tekit.protocol.LiveFloatOpen
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Owns the display and its display-scoped Pie input forwarder. */
internal class LiveFloatingDisplay private constructor(
    private val display: VirtualDisplay,
    private val callbacks: HandlerThread,
    private val stopped: CountDownLatch,
    private val input: Any,
    private val forwardEvent: Method,
    private var width: Int,
    private var height: Int,
    private var densityDpi: Int,
) {
    val id: Int get() = display.display.displayId

    fun projection(): FloatingDisplayProjection {
        val screen = display.display
        val logical = Point().also(screen::getRealSize)
        val mode = screen.mode
        return FloatingDisplayProjection(logical.x, logical.y, screen.rotation, mode.physicalWidth, mode.physicalHeight)
    }

    fun forward(event: MotionEvent) {
        if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) forwardEvent.invoke(input, event)
    }

    fun updateTapRegion(session: IBinder, window: IBinder, left: Int, top: Int, width: Int, height: Int) {
        val (sessionFromBinder, windowFromBinder, update) = tapRegionMethods
        update.invoke(sessionFromBinder.invoke(null, session), windowFromBinder.invoke(null, window),
            0, left, top, width, height)
    }

    fun configure(surface: Surface?, width: Int, height: Int, densityDpi: Int) {
        if (surface != null && (this.width != width || this.height != height || this.densityDpi != densityDpi)) {
            display.resize(width, height, densityDpi)
            this.width = width
            this.height = height
            this.densityDpi = densityDpi
        }
        display.surface = surface
    }

    fun release() {
        try {
            try {
                display.surface = null
            } finally {
                display.release()
            }
            check(stopped.await(2, TimeUnit.SECONDS)) { "The floating display did not stop" }
        } finally {
            callbacks.quitSafely()
        }
    }

    companion object {
        private const val ROTATES_WITH_CONTENT = 1 shl 7
        private val tapRegionMethods by lazy {
            val session = Class.forName("android.view.IWindowSession")
            val window = Class.forName("android.view.IWindow")
            Triple(
                Class.forName("${session.name}\$Stub").getMethod("asInterface", IBinder::class.java),
                Class.forName("${window.name}\$Stub").getMethod("asInterface", IBinder::class.java),
                session.getMethod("updateTapExcludeRegion", window, *Array(5) { Int::class.javaPrimitiveType }),
            )
        }

        @Suppress("DEPRECATION")
        fun create(manager: DisplayManager, target: Surface, size: LiveFloatOpen): LiveFloatingDisplay {
            val primarySize = Point()
            manager.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(primarySize)
            // Pie sizes the display's bufferless parent layers once. They follow a task on reparent.
            val bootstrapWidth = maxOf(size.width, primarySize.x, primarySize.y)
            val callbacks = HandlerThread("tekit-live-display").apply { start() }
            val stopped = CountDownLatch(1)
            var created: VirtualDisplay? = null
            try {
                val display = checkNotNull(manager.createVirtualDisplay(
                    "Tekit floating display", bootstrapWidth, size.height, size.densityDpi, target,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        ROTATES_WITH_CONTENT,
                    object : VirtualDisplay.Callback() {
                        override fun onStopped() = stopped.countDown()
                    }, Handler(callbacks.looper),
                )) { "Android did not create the floating display" }
                created = display
                val inputManager = Class.forName("android.hardware.input.InputManager")
                val managerInstance = inputManager.getMethod("getInstance").invoke(null)
                val forwarder = checkNotNull(inputManager.getMethod("createInputForwarder", Int::class.javaPrimitiveType)
                    .invoke(managerInstance, display.display.displayId))
                val forwardEvent = Class.forName("android.app.IInputForwarder").getMethod("forwardEvent", InputEvent::class.java)
                return LiveFloatingDisplay(display, callbacks, stopped, forwarder, forwardEvent,
                    bootstrapWidth, size.height, size.densityDpi)
            } catch (failure: Exception) {
                try {
                    created?.release()
                } finally {
                    callbacks.quitSafely()
                }
                throw failure
            }
        }
    }
}
