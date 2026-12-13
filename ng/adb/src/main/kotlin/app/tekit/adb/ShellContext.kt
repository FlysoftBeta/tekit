package app.tekit.adb

import android.content.Context
import android.content.pm.PackageManager
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * The Contexts of the bootstrap process.
 *
 * A process started with `app_process` has no ActivityThread and therefore no Context.
 * `ActivityThread.systemMain().getSystemContext()` builds one whose services run as the calling
 * uid (shell, 2000). That Context's package name is `android` (uid 1000), so it is only used for
 * the PackageManager: the APK metadata and the install verification.
 *
 * Settings and AppOps must present the shell package rather than the framework package, so the
 * bootstrap creates a `com.android.shell` package Context: the settings provider receives that
 * package name, and AppOps uses that Context's manager.
 *
 * Failures are returned as a [BootstrapFailure] naming the failed step. There is no fallback to
 * the `android` package.
 */
internal object ShellContext {
    /** The system Context, used for the PackageManager. */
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

    /** The `com.android.shell` package Context over [system], used for settings and AppOps. */
    fun shellContext(system: Context): Context = try {
        system.createPackageContext(SHELL_PACKAGE, 0)
    } catch (failure: PackageManager.NameNotFoundException) {
        throw mapFailure("create the $SHELL_PACKAGE package context", failure)
    } catch (failure: SecurityException) {
        throw mapFailure("create the $SHELL_PACKAGE package context", failure)
    } catch (failure: RuntimeException) {
        throw mapFailure("create the $SHELL_PACKAGE package context", failure)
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
    private const val SHELL_PACKAGE = "com.android.shell"
}
