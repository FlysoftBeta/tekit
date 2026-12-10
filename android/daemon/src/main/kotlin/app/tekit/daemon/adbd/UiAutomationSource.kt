package app.tekit.daemon.adbd

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import app.tekit.activation.AccessibilityUiNode
import app.tekit.activation.ActivationProgress
import app.tekit.activation.ActivationStep
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.RootSource
import app.tekit.activation.UiNode
import app.tekit.daemon.core.deploy.Release
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/** Adapts the UiAutomation window to the node interface shared with the App's AccessibilityService. */
internal class UiAutomationSource(private val automation: UiAutomation) : RootSource {
    override fun activeRoot(): UiNode? =
        automation.rootInActiveWindow?.let { AccessibilityUiNode(it) }

    override fun pressHome(): Boolean =
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    /** Engineering-mode list rows are not clickable; inject a tap at the node centre instead. */
    override fun tap(x: Int, y: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(now, now + TAP_DURATION_MS, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        return try {
            automation.injectInputEvent(down, true) && automation.injectInputEvent(up, true)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private companion object {
        const val TAP_DURATION_MS = 50L
    }
}

/**
 * Creates and connects the platform accessibility client (`android.app.UiAutomation`) on Android 9.
 *
 * This is not the `uiautomator` test framework: it is the system API that speaks the accessibility
 * protocol and is the only way a shell-uid process can read and act on another app's window before
 * tekit is installed. Android 9 has no `Context` constructor, so the connection object is created
 * locally and passed to `UiAutomation(Looper, IUiAutomationConnection)`; uid 2000 holds
 * `RETRIEVE_WINDOW_CONTENT`, which is what the accessibility service checks.
 */
internal object UiAutomationFactory {
    fun create(): UiAutomation {
        val type = loadClass("android.app.UiAutomation")
        val connection = newInstance(loadClass("android.app.UiAutomationConnection"))
        val interfaceType = loadClass("android.app.IUiAutomationConnection")
        val constructor = try {
            type.getDeclaredConstructor(Looper::class.java, interfaceType).apply { isAccessible = true }
        } catch (failure: NoSuchMethodException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "UiAutomation(Looper, IUiAutomationConnection) is unavailable on this platform",
                failure,
            )
        }
        val instance = try {
            constructor.newInstance(Looper.getMainLooper(), connection)
        } catch (failure: InvocationTargetException) {
            throw translate("could not create UiAutomation", failure.targetException)
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(ErrorCode.INTERNAL, "could not create UiAutomation: ${failure.describe()}", failure)
        }
        invoke("could not connect UiAutomation") {
            type.getMethod("connect").invoke(instance)
        }
        return instance as? UiAutomation
            ?: throw RpcException(ErrorCode.INTERNAL, "UiAutomation has an unexpected type")
    }

    private fun loadClass(name: String): Class<*> = try {
        Class.forName(name)
    } catch (failure: ClassNotFoundException) {
        throw RpcException(ErrorCode.INTERNAL, "$name is unavailable on this platform", failure)
    }

    private fun newInstance(type: Class<*>): Any = try {
        type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    } catch (failure: InvocationTargetException) {
        throw translate("could not create ${type.name}", failure.targetException)
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(ErrorCode.INTERNAL, "could not create ${type.name}: ${failure.describe()}", failure)
    }

    private fun invoke(message: String, block: () -> Any?): Any? = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw translate(message, failure.targetException)
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(ErrorCode.INTERNAL, "$message: ${failure.describe()}", failure)
    }

    private fun translate(message: String, cause: Throwable): RpcException = when (cause) {
        is SecurityException -> RpcException(ErrorCode.PERMISSION_DENIED, message, cause)
        else -> RpcException(ErrorCode.INTERNAL, "$message: ${cause.describe()}", cause)
    }
}

/**
 * Drives the engineering-mode UI through UiAutomation on one thread. connect, the node polling and
 * disconnect all run on the same thread because the automation object is thread-confined.
 */
internal class UiAutomationDriver {
    fun drive(): ActivationProgress {
        val automation = UiAutomationFactory.create()
        try {
            val automator = EngineerModeAutomator(UiAutomationSource(automation), Endpoints.engineerBootCommand(Release.home))
            var progress = automator.start()
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                progress = automator.tick()
                if (progress.step == ActivationStep.DONE || progress.step == ActivationStep.FAILED) return progress
                Thread.sleep(TICK_MS)
            }
            val stuck = progress.message?.let { " (${progress.step}: $it)" } ?: " (${progress.step})"
            return automator.fail("the engineering-mode UI did not complete within ${DEADLINE_MS / 1000}s$stuck")
        } finally {
            disconnect(automation)
        }
    }

    private fun disconnect(automation: UiAutomation) {
        try {
            UiAutomation::class.java.getMethod("disconnect").invoke(automation)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not disconnect UiAutomation: ${failure.describe()}")
        } catch (failure: SecurityException) {
            Log.w(TAG, "could not disconnect UiAutomation: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "tekadbd"
        const val DEADLINE_MS = 60_000L
        const val TICK_MS = 300L
    }
}
