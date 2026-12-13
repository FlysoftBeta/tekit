package app.tekit.adb

import android.content.Context
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * The system [Context] of the bootstrap process.
 *
 * A process started with `app_process` has no ActivityThread and therefore no Context.
 * `ActivityThread.systemMain().getSystemContext()` builds one whose services run as the calling
 * uid (shell, 2000): the bootstrap uses its [android.content.pm.PackageManager] for the APK
 * metadata and the install verification, and its [android.app.AppOpsManager] for the VPN AppOp.
 * Settings and the install session use their system services directly; this Context is not a
 * write path to the OEM provider.
 *
 * Every reflective failure is unwrapped once here and returned as a [BootstrapFailure] naming the
 * failed step.
 */
internal object ShellContext {
    fun systemContext(): Context {
        val activityThread = reflective("load android.app.ActivityThread") {
            Class.forName(ACTIVITY_THREAD)
        }
        val thread = reflective("create the system ActivityThread") {
            activityThread.getMethod("systemMain").invoke(null)
        }
        return reflective("read the system context") {
            activityThread.getMethod("getSystemContext").invoke(thread) as? Context
                ?: throw BootstrapFailure("ActivityThread.getSystemContext() returned null")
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

    private fun mapFailure(step: String, failure: Throwable): BootstrapFailure {
        if (failure is BootstrapFailure) {
            return failure
        }
        return BootstrapFailure("could not $step: ${failure.describe()}", failure)
    }

    private const val ACTIVITY_THREAD = "android.app.ActivityThread"
}
