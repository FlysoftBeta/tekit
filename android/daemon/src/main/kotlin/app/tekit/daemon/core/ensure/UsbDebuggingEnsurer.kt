package app.tekit.daemon.core.ensure

import android.app.ContentProviderHolder
import android.app.IActivityManager
import android.content.ContentValues
import android.content.IContentProvider
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.daemon.core.SettingsSecure
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlinx.coroutines.delay

/**
 * Keeps USB debugging (adb) at [DevicePolicy.usbDebugging] through the OEM mdmservice.
 *
 * The policy part makes the MDM allow USB and adb: tekit keeps one helper-policy row
 * ([Endpoints.MDM_USB_DEBUG_DEVICE_POLICY], type [Endpoints.MDM_HELPER_POLICY_TYPE]) in mdmservice's
 * database, written through [Endpoints.MDM_POLICY_HELPER_AUTHORITY] rather than the database file so
 * the write runs under mdmservice's own UID and the provider notifies its policy observer. The
 * observer re-merges the policy sources and re-applies the device policy: the debugging restriction
 * is lifted and the merged policy the USB receiver checks is refreshed, so it reports no violation.
 * teksystemd then sets `adb_enabled` itself, because the OEM apply is asynchronous and whether its
 * `turnOnAdb` reaches the setting depends on the model.
 *
 * The provider is reached through the external-provider handle, the same mechanism [IflyLogin] uses;
 * the system Context from `ActivityThread.systemMain()` has no ContentResolver.
 */
internal class UsbDebuggingEnsurer : Ensurer {
    override val id = "usb-debugging"
    override val requiresPolicy = true

    /** The value last brought to the device; guarded by the engine's write mutex. */
    private var settled: Boolean? = null

    override suspend fun apply(desired: DevicePolicy) {
        val enabled = desired.usbDebugging
        // Re-asserting the helper policy notifies the MDM observer, so a state that already holds is left alone.
        if (settled == enabled && adbEnabled() == enabled) return
        ensure(enabled)
        settled = enabled
    }

    override suspend fun restore(desired: DevicePolicy) {
        // The helper-policy row is removed by the teardown MDM_POLICY step (removeUsbPolicy); restore
        // here only undoes the setting this ensurer keeps live.
        settled = null
        setAdb(false)
    }

    private fun adbEnabled(): Boolean = SettingsSecure.getGlobal(Endpoints.SETTING_ADB_ENABLED) == "1"

    private suspend fun ensure(enabled: Boolean) {
        withProvider { provider ->
            if (enabled) {
                assertPolicy(provider)
            } else {
                removePolicy(provider)
            }
        }
        setAdb(enabled)
    }

    /** Deletes tekit's helper policy and leaves `adb_enabled` alone; part of uninstalling tekit. */
    suspend fun removePolicy() {
        withProvider { provider -> removePolicy(provider) }
    }

    private suspend fun setAdb(enabled: Boolean) {
        // The MDM applies the policy asynchronously after the provider write, and while its
        // debugging restriction is still in place SettingsProvider refuses `adb_enabled=1`.
        // Re-assert until the value sticks; a later ensure retries if it does not.
        val value = if (enabled) "1" else "0"
        val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
        while (true) {
            SettingsSecure.putGlobal(Endpoints.SETTING_ADB_ENABLED, value)
            if (SettingsSecure.getGlobal(Endpoints.SETTING_ADB_ENABLED) == value) return
            if (System.currentTimeMillis() >= deadline) {
                Log.w(TAG, "adb_enabled did not become $value")
                return
            }
            delay(SETTLE_RETRY_MS)
        }
    }

    /**
     * tekit identifies its row by the exact [Endpoints.MDM_USB_DEBUG_DEVICE_POLICY] payload. Updating
     * it in place keeps its `_id` and notifies the observer without a moment in which the policy stops
     * allowing adb; only a missing row is inserted.
     */
    private fun assertPolicy(provider: IContentProvider) {
        val values = ContentValues().apply {
            put(Endpoints.MDM_POLICY_DEVICE_KEY, Endpoints.MDM_USB_DEBUG_DEVICE_POLICY)
            put(Endpoints.MDM_POLICY_TYPE_KEY, Endpoints.MDM_HELPER_POLICY_TYPE)
        }
        val updated = mutate(provider, "update", values, SELECTION)
        if (updated < 0) {
            throw RpcException(ErrorCode.INTERNAL, "the MDM could not update the helper policy")
        }
        if (updated == 0) {
            mutate(provider, "insert", values, null)
        }
    }

    private fun removePolicy(provider: IContentProvider) {
        val deleted = mutate(provider, "delete", null, SELECTION)
        if (deleted < 0) {
            throw RpcException(ErrorCode.INTERNAL, "the MDM could not remove the helper policy")
        }
    }

    /**
     * Invokes `insert`, `update` or `delete` on the provider and returns its row count (0 for insert).
     * The three methods changed shape across releases: Android 11 puts the selection in a `Bundle`
     * and adds an attribution tag, Android 12 replaces the calling package with an
     * `AttributionSource`, and earlier releases take a selection string and array. The interface
     * also keeps deprecated string variants, so the shape is chosen by the running release.
     */
    private fun mutate(
        provider: IContentProvider,
        name: String,
        values: ContentValues?,
        selection: String?,
    ): Int {
        val method = provider.javaClass.methods.firstOrNull { candidate ->
            candidate.name == name &&
                candidate.parameterTypes.any { it == ContentValues::class.java } == (values != null) &&
                currentShape(candidate.parameterTypes)
        } ?: throw RpcException(ErrorCode.INTERNAL, "the helper-policy provider has no $name")
        val selectionInBundle = method.parameterTypes.contains(Bundle::class.java)
        val args = method.parameterTypes.mapIndexed { index, type ->
            when {
                type == ContentValues::class.java -> values
                    ?: throw RpcException(ErrorCode.INTERNAL, "$name takes no values")
                type == Uri::class.java -> uri
                type == Array<String>::class.java -> selectionArgs
                type == Bundle::class.java -> if (selection == null) null else selectionBundle(selection)
                type == String::class.java -> when {
                    index == 0 -> CALLING_PACKAGE
                    selection == null || selectionInBundle -> null
                    else -> selection
                }
                type.name == ATTRIBUTION_SOURCE_CLASS -> attributionSource()
                else -> throw RpcException(ErrorCode.INTERNAL, "unexpected $name parameter ${type.name}")
            }
        }.toTypedArray()
        val result = try {
            method.invoke(provider, *args)
        } catch (failure: InvocationTargetException) {
            throw mapError(failure.targetException ?: failure)
        } catch (failure: IllegalAccessException) {
            throw RpcException(ErrorCode.INTERNAL, "the helper-policy provider is not accessible", failure)
        }
        return result as? Int ?: 0
    }

    private fun currentShape(parameterTypes: Array<Class<*>>): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            parameterTypes.firstOrNull()?.name == ATTRIBUTION_SOURCE_CLASS
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            parameterTypes.contains(Bundle::class.java)
        else -> !parameterTypes.contains(Bundle::class.java)
    }

    /** The provider's `delete`/`update` read the SQL selection keys; `ContentResolver.createSqlQueryBundle` uses the same. */
    private fun selectionBundle(selection: String): Bundle = Bundle().apply {
        putString(QUERY_ARG_SQL_SELECTION, selection)
        putStringArray(QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
    }

    private fun mapError(cause: Throwable): RpcException = when (cause) {
        is RpcException -> cause
        is SecurityException -> RpcException(
            ErrorCode.PERMISSION_DENIED,
            "the MDM denied the policy write: ${cause.describe()}",
            cause,
        )
        is RemoteException -> RpcException(
            ErrorCode.UNAVAILABLE,
            "the MDM policy write failed: ${cause.describe()}",
            cause,
        )
        else -> RpcException(ErrorCode.INTERNAL, "the MDM policy write failed: ${cause.describe()}", cause)
    }

    private suspend fun <T> withProvider(block: (IContentProvider) -> T): T {
        val activityManager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw RpcException(ErrorCode.INTERNAL, "activity manager is unavailable")
        val deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS
        while (true) {
            val token = Binder()
            val holder = acquire(activityManager, token)
            if (holder?.provider != null) {
                try {
                    return block(holder.provider!!)
                } finally {
                    release(activityManager, token)
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the MDM policy provider is not available")
            }
            delay(RETRY_MS)
        }
    }

    private fun acquire(activityManager: IActivityManager, token: Binder): ContentProviderHolder? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activityManager.getContentProviderExternal(AUTHORITY, Endpoints.USER_ID, token, CALLING_PACKAGE)
            } else {
                activityManager.getContentProviderExternal(AUTHORITY, Endpoints.USER_ID, token)
            }
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the MDM policy provider denied access: ${failure.describe()}",
                failure,
            )
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "could not open the MDM policy provider: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not open the MDM policy provider: ${failure.describe()}",
                failure,
            )
        }

    private fun release(activityManager: IActivityManager, token: Binder) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activityManager.removeContentProviderExternalAsUser(AUTHORITY, token, Endpoints.USER_ID)
            } else {
                activityManager.removeContentProviderExternal(AUTHORITY, token)
            }
        } catch (failure: RemoteException) {
            // The provider may already be gone; nothing local is left to release.
        } catch (failure: RuntimeException) {
            // Same as above.
        }
    }

    private fun attributionSource(): Any {
        val builderClass = Class.forName(ATTRIBUTION_SOURCE_BUILDER_CLASS)
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, CALLING_PACKAGE)
        return builderClass.getMethod("build").invoke(builder)
            ?: throw RpcException(ErrorCode.INTERNAL, "the calling identity is null")
    }

    private companion object {
        private val uri: Uri = Uri.parse(Endpoints.MDM_POLICY_HELPER_URI)
        private val selectionArgs = arrayOf(Endpoints.MDM_USB_DEBUG_DEVICE_POLICY)
        private const val AUTHORITY = Endpoints.MDM_POLICY_HELPER_AUTHORITY
        private const val CALLING_PACKAGE = "android"
        private const val ATTRIBUTION_SOURCE_CLASS = "android.content.AttributionSource"
        private const val ATTRIBUTION_SOURCE_BUILDER_CLASS = "android.content.AttributionSource\$Builder"
        private const val QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection"
        private const val QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args"
        private const val SELECTION = "${Endpoints.MDM_POLICY_DEVICE_COLUMN}=?"
        private const val ACQUIRE_TIMEOUT_MS = 2_000L
        private const val RETRY_MS = 200L
        private const val SETTLE_TIMEOUT_MS = 2_000L
        private const val SETTLE_RETRY_MS = 200L
        private const val TAG = "teksystemd-usbdebug"
    }
}
