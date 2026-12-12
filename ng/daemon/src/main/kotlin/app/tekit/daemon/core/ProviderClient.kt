package app.tekit.daemon.core

import android.app.ContentProviderHolder
import android.app.IActivityManager
import android.content.ContentValues
import android.content.IContentProvider
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import java.io.Closeable
import java.lang.reflect.InvocationTargetException

/**
 * Opens OEM ContentProviders through IActivityManager's external handle. The system Context has no
 * ProcessRecord, so a normal ContentResolver cannot be used here.
 */
internal object ProviderClient {
    const val CALLING_PACKAGE = "android"
    const val USER_ID = 0

    private const val TAG = "tekit-daemon-provider"
    private const val RETRY_MS = 200L
    private const val ACQUIRE_TIMEOUT_MS = 2_000L

    class Args(
        val values: ContentValues? = null,
        val projection: Array<String>? = null,
        val selection: String? = null,
        val selectionArgs: Array<String>? = null,
    )

    fun activityManager(): IActivityManager =
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw IllegalStateException("activity manager is unavailable")

    class ProviderHandle internal constructor(
        val provider: IContentProvider,
        private val manager: IActivityManager,
        private val authority: String,
        private val token: IBinder,
    ) : Closeable {
        override fun close() = release(manager, authority, token)
    }

    fun <T> withProvider(authority: String, block: (IContentProvider) -> T): T =
        open(authority).use { handle -> block(handle.provider) }

    fun open(authority: String): ProviderHandle {
        val manager = activityManager()
        val deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS
        while (true) {
            val token = Binder()
            val holder: ContentProviderHolder? = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    manager.getContentProviderExternal(authority, USER_ID, token, CALLING_PACKAGE)
                } else {
                    manager.getContentProviderExternal(authority, USER_ID, token)
                }
            } catch (failure: SecurityException) {
                throw IllegalStateException("denied provider $authority", failure)
            } catch (failure: RemoteException) {
                null
            }
            val provider = holder?.provider
            if (provider != null) {
                return ProviderHandle(provider, manager, authority, token)
            }
            if (System.currentTimeMillis() >= deadline) {
                throw IllegalStateException("provider $authority is unavailable")
            }
            try {
                Thread.sleep(RETRY_MS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("interrupted while waiting for $authority", failure)
            }
        }
    }

    fun call(provider: IContentProvider, authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val source = attributionSource(CALLING_PACKAGE)
            val methodRef = provider.javaClass.methods.firstOrNull {
                it.name == "call" && it.parameterTypes.size == 5 &&
                    it.parameterTypes[0].name == "android.content.AttributionSource"
            } ?: throw IllegalStateException("call(AttributionSource, ...) is unavailable")
            return try {
                methodRef.invoke(provider, source, authority, method, arg, extras) as Bundle?
            } catch (failure: InvocationTargetException) {
                throw failure.targetException ?: failure
            }
        }
        return try {
            provider.call(CALLING_PACKAGE, authority, method, arg, extras)
        } catch (failure: NoSuchMethodError) {
            provider.call(CALLING_PACKAGE, method, arg, extras)
        }
    }

    fun openAsset(provider: IContentProvider, uri: Uri): AssetFileDescriptor {
        val method = provider.javaClass.methods.firstOrNull {
            it.name == "openAssetFile" && it.parameterTypes.size == 4 &&
                (it.parameterTypes[0] == String::class.java ||
                    it.parameterTypes[0].name == "android.content.AttributionSource")
        } ?: throw IllegalStateException("openAssetFile is unavailable")
        val caller = if (method.parameterTypes[0] == String::class.java) {
            CALLING_PACKAGE
        } else {
            attributionSource(CALLING_PACKAGE)
        }
        return try {
            method.invoke(provider, caller, uri, "r", null) as? AssetFileDescriptor
                ?: throw IllegalStateException("asset is empty: $uri")
        } catch (failure: InvocationTargetException) {
            throw failure.targetException ?: failure
        }
    }

    fun invoke(provider: IContentProvider, uri: Uri, method: String, args: Args): Any? {
        val hasValues = args.values != null
        val candidate = provider.javaClass.methods.firstOrNull { methodRef ->
            methodRef.name == method &&
                methodRef.parameterTypes.any { it == ContentValues::class.java } == hasValues &&
                supported(methodRef.parameterTypes)
        } ?: throw IllegalStateException("no supported $method on this provider")
        val types = candidate.parameterTypes
        val inBundle = types.contains(Bundle::class.java)
        val arrays = when {
            types.count { it == Array<String>::class.java } == 2 -> listOf(args.projection, args.selectionArgs)
            method == "query" -> listOf(args.projection)
            else -> listOf(args.selectionArgs)
        }
        var nextArray = 0
        var selectionPassed = false
        val values = types.mapIndexed { index, type ->
            when (type) {
                ContentValues::class.java -> args.values
                Uri::class.java -> uri
                Array<String>::class.java -> arrays[nextArray++]
                Bundle::class.java -> if (args.selection == null) {
                    null
                } else {
                    Bundle().apply {
                        putString("android:query-arg-sql-selection", args.selection)
                        putStringArray("android:query-arg-sql-selection-args", args.selectionArgs)
                    }
                }
                String::class.java -> when {
                    index == 0 -> CALLING_PACKAGE
                    inBundle || selectionPassed -> null
                    else -> args.selection.also { selectionPassed = true }
                }
                else -> when (type.name) {
                    "android.content.AttributionSource" -> attributionSource(CALLING_PACKAGE)
                    "android.os.ICancellationSignal" -> null
                    else -> throw IllegalStateException("unexpected provider parameter ${type.name}")
                }
            }
        }.toTypedArray()
        return try {
            candidate.invoke(provider, *values)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException ?: failure
        }
    }

    private fun supported(types: Array<Class<*>>): Boolean = types.all {
        it == ContentValues::class.java || it == Uri::class.java ||
            it == Array<String>::class.java || it == Bundle::class.java ||
            it == String::class.java ||
            it.name == "android.content.AttributionSource" ||
            it.name == "android.os.ICancellationSignal"
    }

    private fun release(manager: IActivityManager, authority: String, token: IBinder) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                manager.removeContentProviderExternalAsUser(authority, token, USER_ID)
            } else {
                manager.removeContentProviderExternal(authority, token)
            }
        } catch (failure: RemoteException) {
            Log.w(TAG, "could not release provider $authority", failure)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not release provider $authority", failure)
        }
    }

    private fun attributionSource(packageName: String): Any {
        val builder = Class.forName("android.content.AttributionSource\$Builder")
        val instance = builder.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
        builder.getMethod("setPackageName", String::class.java).invoke(instance, packageName)
        return builder.getMethod("build").invoke(instance)!!
    }
}
