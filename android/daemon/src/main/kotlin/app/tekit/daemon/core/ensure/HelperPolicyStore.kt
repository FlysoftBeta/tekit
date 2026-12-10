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
import app.tekit.daemon.core.mdm.IflyLogin
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.delay

/**
 * Owns one row in the OEM mdmservice helper-policy table, identified by its [device] payload.
 *
 * Writing a row through [Endpoints.MDM_POLICY_HELPER_AUTHORITY] both persists it in mdmservice's own
 * database (so its UID owns the write) and notifies its policy observer, which re-merges the policy
 * sources and re-applies the device policy. The merged device policy is a map of `DevComponent.Code`
 * to state (`0` disabled, `1` allowed, `2` unset); this row sets its components to `1`, so the MDM
 * stops the matching restriction. tekit owns exactly the row whose `DEVICE` equals [device] and never
 * touches other rows.
 *
 * The provider is reached through the external-provider handle, the same mechanism [IflyLogin] uses;
 * the system Context from `ActivityThread.systemMain()` has no ContentResolver.
 */
internal class HelperPolicyStore(
    private val device: String,
    private val type: Int,
) {
    private val selectionArgs = arrayOf(device)

    /**
     * Updates tekit's row in place, inserting it only when missing. Keeping the `_id` notifies the
     * observer without a moment in which the policy stops allowing the components.
     */
    suspend fun assert() = withProvider { provider ->
        val values = ContentValues().apply {
            put(Endpoints.MDM_POLICY_DEVICE_KEY, device)
            put(Endpoints.MDM_POLICY_TYPE_KEY, type)
        }
        val updated = mutate(provider, "update", values, SELECTION)
        if (updated < 0) {
            throw RpcException(ErrorCode.INTERNAL, "the MDM could not update the helper policy")
        }
        if (updated == 0) {
            mutate(provider, "insert", values, null)
        }
    }

    /** Deletes tekit's row and leaves OEM rows alone. */
    suspend fun remove() = withProvider { provider ->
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
        val args = method.parameterTypes.mapIndexed { index, paramType ->
            when {
                paramType == ContentValues::class.java -> values
                    ?: throw RpcException(ErrorCode.INTERNAL, "$name takes no values")
                paramType == Uri::class.java -> uri
                paramType == Array<String>::class.java -> selectionArgs
                paramType == Bundle::class.java -> if (selection == null) null else selectionBundle(selection)
                paramType == String::class.java -> when {
                    index == 0 -> CALLING_PACKAGE
                    selection == null || selectionInBundle -> null
                    else -> selection
                }
                paramType.name == ATTRIBUTION_SOURCE_CLASS -> attributionSource()
                else -> throw RpcException(ErrorCode.INTERNAL, "unexpected $name parameter ${paramType.name}")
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
        private const val AUTHORITY = Endpoints.MDM_POLICY_HELPER_AUTHORITY
        private const val CALLING_PACKAGE = "android"
        private const val ATTRIBUTION_SOURCE_CLASS = "android.content.AttributionSource"
        private const val ATTRIBUTION_SOURCE_BUILDER_CLASS = "android.content.AttributionSource\$Builder"
        private const val QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection"
        private const val QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args"
        private const val SELECTION = "${Endpoints.MDM_POLICY_DEVICE_COLUMN}=?"
        private const val ACQUIRE_TIMEOUT_MS = 2_000L
        private const val RETRY_MS = 200L
    }
}
