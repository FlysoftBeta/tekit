package app.tekit.daemon

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.HandlerThread
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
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

    fun forward(event: MotionEvent) {
        if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) forwardEvent.invoke(input, event)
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
        fun create(manager: DisplayManager, target: Surface, size: LiveFloatOpen): LiveFloatingDisplay {
            val callbacks = HandlerThread("tekit-live-display").apply { start() }
            val stopped = CountDownLatch(1)
            var created: VirtualDisplay? = null
            try {
                val display = checkNotNull(manager.createVirtualDisplay(
                    "Tekit floating display", size.width, size.height, size.densityDpi, target,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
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
                    size.width, size.height, size.densityDpi)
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
