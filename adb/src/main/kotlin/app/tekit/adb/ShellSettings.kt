package app.tekit.adb

import android.app.IActivityManager
import android.content.IContentProvider
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.os.ServiceManager
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * `Settings.Secure` / `Settings.Global` for the shell bootstrap, through the settings provider.
 *
 * A shell-uid process without an ActivityManager ProcessRecord cannot use
 * `Context.contentResolver`; `IActivityManager.getContentProviderExternal("settings", 0, token)`
 * returns a provider handle that the shell is allowed to hold. The provider's own permission
 * checks still apply, and the shell uid holds the grants they require.
 *
 * The provider checks that the calling package belongs to the caller uid. The bootstrap runs as
 * uid 2000 and must present `com.android.shell`; presenting the framework package `android`
 * (uid 1000) is rejected.
 *
 * Every operation opens and releases its own handle, so no provider state outlives one call.
 */
internal object ShellSettings {
    /** Reads `Settings.Global[key]`; `null` when the setting is unset. */
    fun getGlobal(key: String): String? = read(GLOBAL_GET, key)

    fun putGlobal(key: String, value: String) = write(GLOBAL_PUT, key, value)

    /** Reads `Settings.Secure[key]`; `null` when the setting is unset. */
    fun getSecure(key: String): String? = read(SECURE_GET, key)

    fun putSecure(key: String, value: String) = write(SECURE_PUT, key, value)

    private fun read(method: String, key: String): String? =
        withProvider { provider -> call(provider, method, key, userArguments())?.getString(VALUE) }

    private fun write(method: String, key: String, value: String) {
        withProvider { provider ->
            call(
                provider,
                method,
                key,
                userArguments().apply { putString(VALUE, value) },
            )
        }
    }

    /**
     * Opens the settings provider, retrying it for two seconds while it is still starting, then
     * releases the handle on every path. The activity manager is re-read per operation so the
     * provider is always released through the binder that opened it.
     */
    private fun <T> withProvider(block: (IContentProvider) -> T): T {
        val activityManager = mapped("get the activity manager") {
            IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
                ?: throw BootstrapFailure("the activity manager is unavailable")
        }
        val deadline = SystemClock.uptimeMillis() + OPEN_TIMEOUT_MS
        while (true) {
            val token = Binder()
            val provider = mapped("open the settings provider") {
                val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    activityManager.getContentProviderExternal(
                        AUTHORITY,
                        Endpoints.USER_ID,
                        token,
                        CALLING_PACKAGE,
                    )
                } else {
                    activityManager.getContentProviderExternal(AUTHORITY, Endpoints.USER_ID, token)
                }
                holder?.provider
            }
            if (provider != null) {
                try {
                    return block(provider)
                } finally {
                    release(activityManager, token)
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw BootstrapFailure("the settings provider is unavailable")
            }
            SystemClock.sleep(OPEN_RETRY_DELAY_MS)
        }
    }

    /**
     * Calls a settings provider method. API 31+ takes an `AttributionSource`; earlier releases
     * take the calling package plus the authority, or the four-argument form on implementations
     * that predate the authority argument.
     */
    private fun call(
        provider: IContentProvider,
        method: String,
        arg: String,
        extras: Bundle,
    ): Bundle? = mapped("call $method on the settings provider") {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callWithAttributionSource(provider, method, arg, extras)
        } else {
            try {
                provider.call(CALLING_PACKAGE, AUTHORITY, method, arg, extras)
            } catch (failure: NoSuchMethodError) {
                provider.call(CALLING_PACKAGE, method, arg, extras)
            }
        }
    }

    private fun callWithAttributionSource(
        provider: IContentProvider,
        method: String,
        arg: String,
        extras: Bundle,
    ): Bundle? {
        val source = attributionSource(CALLING_PACKAGE)
        val overload = provider.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "call" &&
                candidate.parameterTypes.size == 5 &&
                candidate.parameterTypes[0].name == ATTRIBUTION_SOURCE
        } ?: throw BootstrapFailure("the settings provider has no call(AttributionSource, ...)")
        return overload.invoke(provider, source, AUTHORITY, method, arg, extras) as Bundle?
    }

    /** `AttributionSource.Builder(uid).setPackageName(pkg).build()`; built reflectively. */
    private fun attributionSource(packageName: String): Any {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
            .newInstance(Process.myUid())
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, packageName)
        return builderClass.getMethod("build").invoke(builder)
            ?: throw BootstrapFailure("could not build the attribution source")
    }

    private fun release(activityManager: IActivityManager, token: IBinder) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activityManager.removeContentProviderExternalAsUser(
                    AUTHORITY,
                    token,
                    Endpoints.USER_ID,
                )
            } else {
                activityManager.removeContentProviderExternal(AUTHORITY, token)
            }
        } catch (failure: RemoteException) {
            // The provider or the activity manager is gone; nothing local remains to release.
        }
    }

    private fun userArguments(): Bundle = Bundle().apply { putInt(USER_KEY, Endpoints.USER_ID) }

    /** Unwraps reflection targets and maps a provider failure to an operator-facing message. */
    private inline fun <T> mapped(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw mapFailure(what, failure.targetException ?: failure)
    } catch (failure: SecurityException) {
        throw mapFailure(what, failure)
    } catch (failure: RemoteException) {
        throw mapFailure(what, failure)
    } catch (failure: ReflectiveOperationException) {
        throw mapFailure(what, failure)
    } catch (failure: LinkageError) {
        throw mapFailure(what, failure)
    } catch (failure: RuntimeException) {
        throw mapFailure(what, failure)
    }

    private fun mapFailure(what: String, failure: Throwable): BootstrapFailure {
        if (failure is BootstrapFailure) {
            return failure
        }
        val detail = if (failure is SecurityException) {
            "the shell uid is not allowed to $what: ${failure.describe()}"
        } else {
            "could not $what: ${failure.describe()}"
        }
        return BootstrapFailure(detail, failure)
    }

    private const val AUTHORITY = "settings"

    /**
     * The package every provider call is attributed to. `android` belongs to the system uid, so
     * the shell uid cannot present it; `com.android.shell` belongs to uid 2000.
     */
    private const val CALLING_PACKAGE = "com.android.shell"
    private const val ATTRIBUTION_SOURCE = "android.content.AttributionSource"
    private const val GLOBAL_GET = "GET_global"
    private const val GLOBAL_PUT = "PUT_global"
    private const val SECURE_GET = "GET_secure"
    private const val SECURE_PUT = "PUT_secure"
    private const val USER_KEY = "_user"
    private const val VALUE = "value"
    private const val OPEN_TIMEOUT_MS = 2_000L
    private const val OPEN_RETRY_DELAY_MS = 200L
}
