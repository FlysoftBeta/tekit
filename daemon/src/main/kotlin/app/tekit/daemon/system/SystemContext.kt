package app.tekit.daemon.system

import android.content.Context
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * Builds the system-UID [Context] from `ActivityThread.systemMain().getSystemContext()`.
 *
 * A process launched with `app_process` has no ActivityThread and no ActivityManager
 * ProcessRecord; this reflection is the only way to obtain the Context. Every reflective failure
 * is unwrapped once here and returned as an [RpcException] that names the failed step.
 */
internal object SystemContext {
    fun create(): Context {
        val threadClass = reflective("load android.app.ActivityThread") {
            Class.forName(ACTIVITY_THREAD)
        }
        val thread = reflective("create the system ActivityThread") {
            threadClass.getMethod("systemMain").invoke(null)
        }
        return reflective("obtain the system context") {
            threadClass.getMethod("getSystemContext").invoke(thread) as? Context
                ?: throw RpcException(
                    ErrorCode.INTERNAL,
                    "ActivityThread.getSystemContext() returned null",
                )
        }
    }

    private inline fun <T> reflective(step: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw mapFailure(step, failure.targetException ?: failure)
    } catch (failure: ReflectiveOperationException) {
        throw mapFailure(step, failure)
    } catch (failure: LinkageError) {
        throw mapFailure(step, failure)
    }

    private fun mapFailure(step: String, failure: Throwable): RpcException {
        if (failure is RpcException) {
            return failure
        }
        val code = if (failure is SecurityException) {
            ErrorCode.PERMISSION_DENIED
        } else {
            ErrorCode.INTERNAL
        }
        return RpcException(code, "could not $step: ${failure.describe()}", failure)
    }

    private const val ACTIVITY_THREAD = "android.app.ActivityThread"
}
