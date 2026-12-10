package app.tekit.daemon.core.provider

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
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.delay

/**
 * Reaches one OEM mdmservice ContentProvider from teksystemd. The provider is opened through the
 * external-provider handle of `IActivityManager`, which the system Context does not offer, and each
 * call runs as the mdmservice UID because the provider is hosted by that process.
 *
 * The hidden `IContentProvider` methods changed shape across releases: Android 9 takes a selection
 * string and argument array, Android 11 moves the selection into a `Bundle` and adds an attribution
 * tag, Android 12 replaces the calling package with an `AttributionSource`. [invoke] selects the
 * variant of the running release and fills its parameters by type.
 *
 * [name] only labels error messages.
 */
internal class MdmProvider(
    private val name: String,
    private val authority: String,
    val uri: Uri,
) {
    /** The values, projection and selection of one call; each is passed only to a variant that takes it. */
    class Args(
        val values: ContentValues? = null,
        val projection: Array<String>? = null,
        val selection: String? = null,
        val selectionArgs: Array<String>? = null,
    )

    /** Opens the provider, runs [block] with it and releases the handle, retrying while it is starting. */
    suspend fun <T> session(block: suspend (IContentProvider) -> T): T {
        val activityManager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw RpcException(ErrorCode.INTERNAL, "activity manager is unavailable")
        val deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS
        while (true) {
            val token = Binder()
            val holder = acquire(activityManager, token)
            val provider = holder?.provider
            if (provider != null) {
                try {
                    return block(provider)
                } finally {
                    release(activityManager, token)
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the MDM $name provider is not available")
            }
            delay(RETRY_MS)
        }
    }

    /** Invokes `insert`, `update`, `delete` or `query` and returns the provider's result. */
    fun invoke(provider: IContentProvider, method: String, args: Args): Any? {
        val hasValues = args.values != null
        val candidates = provider.javaClass.methods.filter { candidate ->
            candidate.name == method &&
                candidate.parameterTypes.any { it == ContentValues::class.java } == hasValues &&
                supported(candidate.parameterTypes)
        }
        // Prefer the shape the running release documents, but fall back to any supported overload:
        // OEM releases backport or omit individual IContentProvider variants, and the SDK check alone
        // can then match nothing even though the provider answers.
        val candidate = candidates.firstOrNull { currentShape(it.parameterTypes) }
            ?: candidates.minByOrNull { shapeRank(it.parameterTypes) }
            ?: throw RpcException(ErrorCode.INTERNAL, "the MDM $name provider has no $method")
        val types = candidate.parameterTypes
        val selectionInBundle = types.contains(Bundle::class.java)
        val arrays = arrayArguments(method, types.count { it == STRING_ARRAY }, args)
        var nextArray = 0
        var selectionPassed = false
        val callArgs = types.mapIndexed { index, type ->
            when {
                type == ContentValues::class.java -> args.values
                    ?: throw RpcException(ErrorCode.INTERNAL, "$method of the MDM $name provider needs values")
                type == Uri::class.java -> uri
                type == STRING_ARRAY -> arrays[nextArray++]
                type == Bundle::class.java -> if (args.selection == null) null else selectionBundle(args)
                type == String::class.java -> when {
                    index == 0 -> CALLING_PACKAGE
                    selectionInBundle || selectionPassed -> null
                    else -> {
                        selectionPassed = true
                        args.selection
                    }
                }
                type.name == ATTRIBUTION_SOURCE_CLASS -> attributionSource()
                type.name == CANCELLATION_SIGNAL_CLASS -> null
                else -> throw RpcException(ErrorCode.INTERNAL, "unexpected $method parameter ${type.name}")
            }
        }.toTypedArray()
        return try {
            candidate.invoke(provider, *callArgs)
        } catch (failure: InvocationTargetException) {
            throw mapError(failure.targetException ?: failure)
        } catch (failure: IllegalAccessException) {
            throw RpcException(ErrorCode.INTERNAL, "the MDM $name provider is not accessible", failure)
        }
    }

    /** Whether [invoke] knows how to fill every parameter of this overload. */
    private fun supported(parameterTypes: Array<Class<*>>): Boolean = parameterTypes.all { type ->
        type == ContentValues::class.java ||
            type == Uri::class.java ||
            type == STRING_ARRAY ||
            type == Bundle::class.java ||
            type == String::class.java ||
            type.name == ATTRIBUTION_SOURCE_CLASS ||
            type.name == CANCELLATION_SIGNAL_CLASS
    }

    /** Newer overloads first when the expected shape is absent. */
    private fun shapeRank(parameterTypes: Array<Class<*>>): Int = when {
        parameterTypes.firstOrNull()?.name == ATTRIBUTION_SOURCE_CLASS -> 0
        parameterTypes.contains(Bundle::class.java) -> 1
        else -> 2
    }

    /**
     * The string arrays of each variant: Android 9 `query` takes the projection and then the selection
     * arguments, the other variants take one array, the projection for `query` and the selection
     * arguments for `update` and `delete`.
     */
    private fun arrayArguments(method: String, count: Int, args: Args): List<Array<String>?> = when {
        count == 2 -> listOf(args.projection, args.selectionArgs)
        method == "query" -> listOf(args.projection)
        else -> listOf(args.selectionArgs)
    }

    private fun currentShape(parameterTypes: Array<Class<*>>): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            parameterTypes.firstOrNull()?.name == ATTRIBUTION_SOURCE_CLASS
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            parameterTypes.contains(Bundle::class.java)
        else -> !parameterTypes.contains(Bundle::class.java)
    }

    /** The provider's query arguments; `ContentResolver.createSqlQueryBundle` builds the same keys. */
    private fun selectionBundle(args: Args): Bundle = Bundle().apply {
        putString(QUERY_ARG_SQL_SELECTION, args.selection)
        putStringArray(QUERY_ARG_SQL_SELECTION_ARGS, args.selectionArgs)
    }

    private fun mapError(cause: Throwable): RpcException = when (cause) {
        is RpcException -> cause
        is SecurityException -> RpcException(
            ErrorCode.PERMISSION_DENIED,
            "the MDM $name provider denied the call: ${cause.describe()}",
            cause,
        )
        is RemoteException -> RpcException(
            ErrorCode.UNAVAILABLE,
            "the MDM $name provider call failed: ${cause.describe()}",
            cause,
        )
        else -> RpcException(ErrorCode.INTERNAL, "the MDM $name provider call failed: ${cause.describe()}", cause)
    }

    private fun acquire(activityManager: IActivityManager, token: Binder): ContentProviderHolder? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activityManager.getContentProviderExternal(authority, Endpoints.USER_ID, token, CALLING_PACKAGE)
            } else {
                activityManager.getContentProviderExternal(authority, Endpoints.USER_ID, token)
            }
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the MDM $name provider denied access: ${failure.describe()}",
                failure,
            )
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "could not open the MDM $name provider: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not open the MDM $name provider: ${failure.describe()}",
                failure,
            )
        }

    private fun release(activityManager: IActivityManager, token: Binder) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activityManager.removeContentProviderExternalAsUser(authority, token, Endpoints.USER_ID)
            } else {
                activityManager.removeContentProviderExternal(authority, token)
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
        private const val CALLING_PACKAGE = "android"
        private const val ATTRIBUTION_SOURCE_CLASS = "android.content.AttributionSource"
        private const val ATTRIBUTION_SOURCE_BUILDER_CLASS = "android.content.AttributionSource\$Builder"
        private const val CANCELLATION_SIGNAL_CLASS = "android.os.ICancellationSignal"
        private const val QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection"
        private const val QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args"
        private val STRING_ARRAY = Array<String>::class.java
        private const val ACQUIRE_TIMEOUT_MS = 2_000L
        private const val RETRY_MS = 200L
    }
}
