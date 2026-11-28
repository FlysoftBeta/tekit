package app.tekit.daemon.adbd

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.tekit.activation.AccessibilityUiNode
import app.tekit.activation.ActivationProgress
import app.tekit.activation.ActivationStep
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.RootSource
import app.tekit.activation.UiNode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.lang.reflect.InvocationTargetException

/** Adapts the UiAutomation window to the node interface shared with the App's AccessibilityService. */
internal class UiAutomationSource(private val automation: UiAutomation) : RootSource {
    override fun activeRoot(): UiNode? =
        automation.rootInActiveWindow?.let { AccessibilityUiNode(it) }

    override fun pressHome(): Boolean =
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
}

/**
 * Creates and connects the platform accessibility client (`android.app.UiAutomation`). This is not
 * the `uiautomator` test framework: it is the system API that speaks the accessibility protocol and
 * is the only way a shell-uid process can read and act on another app's window before tekit is
 * installed. Its constructor changed over platform versions:
 *
 * - Android 9: `UiAutomation(Looper, IUiAutomationConnection)` with a locally created
 *   `UiAutomationConnection` (uid 2000 holds `RETRIEVE_WINDOW_CONTENT`, which is what the
 *   accessibility service checks);
 * - Android 10+: `UiAutomation(Context, int flags)`.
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
        createLegacy(type)?.let { return it }
        createModern(type, context)?.let { return it }
        throw RpcException(
            ErrorCode.INTERNAL,
            "UiAutomation has no usable constructor: " +
                type.declaredConstructors.joinToString { constructor ->
                    constructor.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName }
                },
        )
    }

    /** Android 9: a local connection object supplies the accessibility registration. */
    private fun createLegacy(type: Class<*>): Any? {
        val connection = try {
            val connectionType = Class.forName("android.app.UiAutomationConnection")
            connectionType.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        } catch (failure: ReflectiveOperationException) {
            return null
        }
        val interfaceType = try {
            Class.forName("android.app.IUiAutomationConnection")
        } catch (failure: ClassNotFoundException) {
            return null
        }
        return construct(
            type,
            arrayOf<Class<*>>(Looper::class.java, interfaceType),
            arrayOf<Any?>(Looper.getMainLooper(), connection),
        )
    }

    /** Android 10+: the platform creates the connection internally. */
    private fun createModern(type: Class<*>, context: Context): Any? =
        construct(
            type,
            arrayOf<Class<*>>(Context::class.java, Int::class.javaPrimitiveType!!),
            arrayOf<Any?>(context, 0),
        ) ?: construct(type, arrayOf<Class<*>>(Context::class.java), arrayOf<Any?>(context))

    private fun construct(type: Class<*>, parameterTypes: Array<Class<*>>, arguments: Array<Any?>): Any? {
        val constructor = try {
            type.getDeclaredConstructor(*parameterTypes).apply { isAccessible = true }
        } catch (failure: NoSuchMethodException) {
            return null
        }
        return try {
            constructor.newInstance(*arguments)
        } catch (failure: InvocationTargetException) {
            throw translate("could not create UiAutomation", failure.targetException)
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(ErrorCode.INTERNAL, "could not create UiAutomation: ${failure.message}", failure)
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
