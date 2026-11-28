package app.tekit.daemon.adbd

import app.tekit.activation.AccessibilityUiNode
import app.tekit.activation.ActivationProgress
import app.tekit.activation.ActivationStep
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.RootSource
import app.tekit.activation.UiNode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.InvocationTargetException

/** Adapts the UiAutomation window to the node interface shared with the App's AccessibilityService. */
internal class UiAutomationSource(private val automation: UiAutomation) : RootSource {
    override fun activeRoot(): UiNode? =
        automation.rootInActiveWindow?.let { AccessibilityUiNode(it) }

    override fun pressHome(): Boolean =
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
}

/**
 * Creates and connects a system `UiAutomation` through reflection. The class is a system API and
 * therefore absent from the public android.jar; both the constructor and `connect` grew overloads
 * over the platform versions, so the wider variant is tried first.
 */
internal object UiAutomationFactory {
    fun create(context: Context): UiAutomation {
        val type = try {
            Class.forName("android.app.UiAutomation")
        } catch (failure: ClassNotFoundException) {
            throw RpcException(ErrorCode.INTERNAL, "android.app.UiAutomation is unavailable", failure)
        }
        val instance = instantiate(type, context)
        connect(type, instance)
        return instance as? UiAutomation
            ?: throw RpcException(ErrorCode.INTERNAL, "UiAutomation has an unexpected type")
    }

    private fun instantiate(type: Class<*>, context: Context): Any {
        val constructor = try {
            type.getDeclaredConstructor(Context::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        } catch (failure: NoSuchMethodException) {
            try {
                type.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
            } catch (fallbackFailure: NoSuchMethodException) {
                throw RpcException(ErrorCode.INTERNAL, "UiAutomation has no usable constructor", fallbackFailure)
            }
        }
        return checkNotNull(invoke("could not create UiAutomation") { constructor.newInstance(context, 0) }) {
            "UiAutomation constructor returned null"
        }
    }

    private fun connect(type: Class<*>, instance: Any) {
        val noArg = try {
            type.getMethod("connect")
        } catch (failure: NoSuchMethodException) {
            null
        }
        if (noArg != null) {
            invoke("could not connect UiAutomation") { noArg.invoke(instance) }
            return
        }
        val withFlags = try {
            type.getMethod("connect", Int::class.javaPrimitiveType)
        } catch (failure: NoSuchMethodException) {
            throw RpcException(ErrorCode.INTERNAL, "UiAutomation has no usable connect method", failure)
        }
        invoke("could not connect UiAutomation") { withFlags.invoke(instance, 0) }
    }

    private fun invoke(message: String, block: () -> Any?): Any? = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw translate(message, failure.targetException)
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(ErrorCode.INTERNAL, "$message: ${failure.message}", failure)
    }

    private fun translate(message: String, cause: Throwable): RpcException = when (cause) {
        is SecurityException -> RpcException(ErrorCode.PERMISSION_DENIED, message, cause)
        else -> RpcException(ErrorCode.INTERNAL, "$message: ${cause.message}", cause)
    }
}

/**
 * Drives the engineering-mode UI through UiAutomation on one thread. connect, the node polling and
 * disconnect all run on the same thread because the automation object is thread-confined.
 */
internal class UiAutomationDriver(private val context: Context) {
    fun drive(): ActivationProgress {
        val automation = UiAutomationFactory.create(context)
        try {
            val automator = EngineerModeAutomator(UiAutomationSource(automation), Endpoints.ENGINEER_BOOT_COMMAND)
            var progress = automator.start()
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                progress = automator.tick()
                if (progress.step == ActivationStep.DONE || progress.step == ActivationStep.FAILED) return progress
                Thread.sleep(TICK_MS)
            }
            return automator.fail("the engineering-mode UI did not complete within ${DEADLINE_MS / 1000}s")
        } finally {
            disconnect(automation)
        }
    }

    private fun disconnect(automation: UiAutomation) {
        try {
            UiAutomation::class.java.getMethod("disconnect").invoke(automation)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not disconnect UiAutomation: ${failure.message}")
        } catch (failure: SecurityException) {
            Log.w(TAG, "could not disconnect UiAutomation: ${failure.message}")
        }
    }

    private companion object {
        const val TAG = "tekadbd"
        const val DEADLINE_MS = 60_000L
        const val TICK_MS = 300L
    }
}
