package app.tekit.daemon.core

import android.app.IActivityManager
import android.content.IContentProvider
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * Settings.Secure access through the settings provider's external provider handle.
 *
 * `Context.contentResolver` needs an ActivityManager ProcessRecord; the system Context created by
 * `ActivityThread.systemMain()` has none, so `Settings.Secure` through it is rejected. The external
 * provider path is the same caller-null mechanism the App bridge already uses.
 */
internal object SettingsSecure {
    private const val AUTHORITY = "settings"
    private const val CALLING_PACKAGE = "android"
    private const val CALL_METHOD_USER_KEY = "_user"
    private const val VALUE_KEY = "value"
    private const val CALL_METHOD_GET_SECURE = "GET_secure"
    private const val CALL_METHOD_PUT_SECURE = "PUT_secure"

    fun get(key: String): String? = withProvider { provider ->
        val result = ProviderCall.call(
            provider,
            CALLING_PACKAGE,
            AUTHORITY,
            CALL_METHOD_GET_SECURE,
            key,
            userArguments(),
        )
        result?.getString(VALUE_KEY)
    }

    fun put(key: String, value: String) {
        withProvider { provider ->
            ProviderCall.call(
                provider,
                CALLING_PACKAGE,
                AUTHORITY,
                CALL_METHOD_PUT_SECURE,
                key,
                userArguments().apply { putString(VALUE_KEY, value) },
            )
        }
    }

    private fun userArguments(): Bundle = Bundle().apply { putInt(CALL_METHOD_USER_KEY, Endpoints.USER_ID) }

    private fun <T> withProvider(block: (IContentProvider) -> T): T {
        val activityManager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        val token = Binder()
        val holder = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activityManager.getContentProviderExternal(
                    AUTHORITY,
                    Endpoints.USER_ID,
                    token,
                    CALLING_PACKAGE,
                )
            } else {
                activityManager.getContentProviderExternal(AUTHORITY, Endpoints.USER_ID, token)
            }
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.UNAVAILABLE, "could not open the settings provider: ${failure.message}", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not open the settings provider: ${failure.message}", failure)
        } ?: throw RpcException(ErrorCode.UNAVAILABLE, "the settings provider is unavailable")
        try {
            val provider = holder.provider
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the settings provider has no binder")
            return block(provider)
        } catch (failure: RpcException) {
            throw failure
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "settings access was denied: ${failure.message}", failure)
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.INTERNAL, "settings access failed: ${failure.message}", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "settings access failed: ${failure.message}", failure)
        } finally {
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
                // The provider may already be gone; there is no local resource to release.
            } catch (failure: RuntimeException) {
                // Same as above.
            }
        }
    }
}
