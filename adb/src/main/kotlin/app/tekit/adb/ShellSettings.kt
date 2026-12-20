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

/** `Settings.Secure` and `Settings.Global` for the shell bootstrap. */
internal object ShellSettings {
    private val settings = ShellProvider("settings", Endpoints.USER_ID)

    /** Reads `Settings.Global[key]`; `null` when the setting is unset. */
    fun getGlobal(key: String): String? = read(GLOBAL_GET, key)

    fun putGlobal(key: String, value: String) = write(GLOBAL_PUT, key, value)

    /** Reads `Settings.Secure[key]`; `null` when the setting is unset. */
    fun getSecure(key: String): String? = read(SECURE_GET, key)

    fun putSecure(key: String, value: String) = write(SECURE_PUT, key, value)

    @Suppress("DEPRECATION")
    private fun read(method: String, key: String): String? {
        val result = checkNotNull(settings.call(method, key, userArguments())) {
            "the settings provider did not return a result for $key"
        }
        return result.get(VALUE) as String?
    }

    private fun write(method: String, key: String, value: String) {
        settings.call(method, key, userArguments().apply { putString(VALUE, value) })
    }

    private fun userArguments(): Bundle = Bundle().apply { putInt(USER_KEY, Endpoints.USER_ID) }

    private const val GLOBAL_GET = "GET_global"
    private const val GLOBAL_PUT = "PUT_global"
    private const val SECURE_GET = "GET_secure"
    private const val SECURE_PUT = "PUT_secure"
    private const val USER_KEY = "_user"
    private const val VALUE = "value"
}

/** Opens an external provider with the shell UID and releases its reference after each call. */
internal class ShellProvider(private val authority: String, private val userId: Int) {
    fun call(method: String, arg: String, extras: Bundle? = null): Bundle? =
        withProvider { provider -> call(provider, method, arg, extras) }

    /**
     * Opens the provider, retrying it for two seconds while it is still starting, then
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
            val provider = mapped("open provider $authority for user $userId") {
                val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    activityManager.getContentProviderExternal(
                        authority,
                        userId,
                        token,
                        CALLING_PACKAGE,
                    )
                } else {
                    activityManager.getContentProviderExternal(authority, userId, token)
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
                throw BootstrapFailure("provider $authority is unavailable for user $userId")
            }
            SystemClock.sleep(OPEN_RETRY_DELAY_MS)
        }
    }

    /**
     * Calls a provider method. API 31+ takes an `AttributionSource`; earlier releases
     * take the calling package plus the authority, or the four-argument form on implementations
     * that predate the authority argument.
     */
    private fun call(
        provider: IContentProvider,
        method: String,
        arg: String,
        extras: Bundle?,
    ): Bundle? = mapped("call $method on provider $authority for user $userId") {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callWithAttributionSource(provider, method, arg, extras)
        } else {
            try {
                provider.call(CALLING_PACKAGE, authority, method, arg, extras)
            } catch (failure: NoSuchMethodError) {
                provider.call(CALLING_PACKAGE, method, arg, extras)
            }
        }
    }

    private fun callWithAttributionSource(
        provider: IContentProvider,
        method: String,
        arg: String,
        extras: Bundle?,
    ): Bundle? {
        val source = attributionSource(CALLING_PACKAGE)
        val overload = provider.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "call" &&
                candidate.parameterTypes.size == 5 &&
                candidate.parameterTypes[0].name == ATTRIBUTION_SOURCE
        } ?: throw BootstrapFailure("provider $authority has no call(AttributionSource, ...)")
        return overload.invoke(provider, source, authority, method, arg, extras) as Bundle?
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
                    authority,
                    token,
                    userId,
                )
            } else {
                activityManager.removeContentProviderExternal(authority, token)
            }
        } catch (failure: RemoteException) {
            // The provider or the activity manager is gone; nothing local remains to release.
        }
    }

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

    /**
     * The package every provider call is attributed to. `android` belongs to the system uid, so
     * the shell uid cannot present it; `com.android.shell` belongs to uid 2000.
     */
    private companion object {
        const val CALLING_PACKAGE = "com.android.shell"
        const val ATTRIBUTION_SOURCE = "android.content.AttributionSource"
        const val OPEN_TIMEOUT_MS = 2_000L
        const val OPEN_RETRY_DELAY_MS = 200L
    }
}
