package app.tekit.daemon.system

import android.app.ActivityManager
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
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException

/**
 * Opens external content providers through `IActivityManager.getContentProviderExternal` and calls
 * them through the hidden [IContentProvider] interface. The system Context has no ActivityManager
 * ProcessRecord, so `Context.contentResolver` is rejected and this is the only provider path.
 *
 * All provider failures leave through this class already translated to [RpcException]; callers do
 * not inspect binder exceptions. The calling package is the attribution-only `android` tag;
 * callers name the Android user, which is user 0 for OEM providers and the Companion user for the
 * tekit bridge.
 */
internal class ProviderClient {
    /**
     * A successfully opened provider and the token that must be released with it. Closing is
     * idempotent; a provider that already died has no local resource left to release.
     */
    class ProviderHandle internal constructor(
        private val activityManager: IActivityManager,
        private val authority: String,
        private val token: IBinder,
        private val userId: Int,
        val provider: IContentProvider,
    ) : AutoCloseable {
        private var closed = false

        override fun close() {
            if (closed) {
                return
            }
            closed = true
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    activityManager.removeContentProviderExternalAsUser(authority, token, userId)
                } else {
                    activityManager.removeContentProviderExternal(authority, token)
                }
            } catch (failure: RemoteException) {
                // The activity manager or the provider process is gone; nothing local remains.
            }
        }
    }

    data class Args(
        val values: ContentValues? = null,
        val projection: Array<String>? = null,
        val selection: String? = null,
        val selectionArgs: Array<String>? = null,
    )

    /**
     * Opens [authority], retrying a provider that is still starting for two seconds. A missing
     * activity manager is UNAVAILABLE, a denied open is PERMISSION_DENIED.
     */
    fun open(authority: String, userId: Int = Endpoints.USER_ID): ProviderHandle {
        val activityManager = activityManager()
        val deadline = SystemClock.uptimeMillis() + OPEN_TIMEOUT_MS
        while (true) {
            val token = Binder()
            val holder = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    activityManager.getContentProviderExternal(authority, userId, token, CALLING_PACKAGE)
                } else {
                    activityManager.getContentProviderExternal(authority, userId, token)
                }
            } catch (failure: SecurityException) {
                throw RpcException(
                    ErrorCode.PERMISSION_DENIED,
                    "access to provider $authority was denied: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "could not open provider $authority: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not open provider $authority: ${failure.describe()}",
                    failure,
                )
            }
            val provider = holder?.provider
            if (provider != null) {
                return ProviderHandle(activityManager, authority, token, userId, provider)
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw RpcException(ErrorCode.UNAVAILABLE, "provider $authority is unavailable")
            }
            SystemClock.sleep(OPEN_RETRY_DELAY_MS)
        }
    }

    fun <T> withProvider(
        authority: String,
        userId: Int = Endpoints.USER_ID,
        block: (IContentProvider) -> T,
    ): T = open(authority, userId).use { block(it.provider) }

    /** Updates the selected rows, inserting the values when the update count is zero or absent. */
    fun upsert(
        provider: IContentProvider,
        uri: Uri,
        values: ContentValues,
        selection: String,
        selectionArgs: Array<String>,
    ) {
        val updated = invoke(
            provider,
            uri,
            "update",
            Args(values = values, selection = selection, selectionArgs = selectionArgs),
        ) as? Int ?: 0
        if (updated == 0) {
            invoke(provider, uri, "insert", Args(values = values))
        }
    }

    /**
     * Calls a provider's `call` method. API 31+ takes an [android.content.AttributionSource];
     * earlier releases take the calling package plus an authority, or the four-argument form on
     * implementations that predate the authority argument.
     */
    fun call(
        provider: IContentProvider,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? = mapped("call $method on $authority") {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callWithAttributionSource(provider, authority, method, arg, extras)
        } else {
            try {
                provider.call(CALLING_PACKAGE, authority, method, arg, extras)
            } catch (failure: NoSuchMethodError) {
                provider.call(CALLING_PACKAGE, method, arg, extras)
            }
        }
    }

    /**
     * Opens a provider file with the four-argument `openAssetFile`; the first argument is a package
     * name before API 31 and an AttributionSource afterwards.
     */
    fun openAssetFile(provider: IContentProvider, uri: Uri): AssetFileDescriptor =
        mapped("open $uri") {
            val overload = provider.javaClass.methods.firstOrNull { candidate ->
                candidate.name == "openAssetFile" &&
                    candidate.parameterTypes.size == 4 &&
                    (candidate.parameterTypes[0] == String::class.java ||
                        candidate.parameterTypes[0].name == ATTRIBUTION_SOURCE)
            } ?: throw RpcException(ErrorCode.INTERNAL, "provider has no openAssetFile overload")
            val caller: Any = if (overload.parameterTypes[0] == String::class.java) {
                CALLING_PACKAGE
            } else {
                attributionSource(CALLING_PACKAGE)
            }
            overload.invoke(provider, caller, uri, "r", null) as? AssetFileDescriptor
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "provider returned no file for $uri")
        }

    /**
     * Runs one of `query` / `insert` / `update` / `delete`, selecting the overload from its
     * parameter types rather than the SDK level: Android 9, 11 and 12 differ in argument count,
     * and OEM providers sometimes drop an overload. Returns a Cursor, Uri, or Int as the provider
     * does.
     */
    fun invoke(provider: IContentProvider, uri: Uri, method: String, args: Args): Any? =
        mapped("$method on $uri") {
            val hasValues = args.values != null
            val overload = provider.javaClass.methods
                .filter { candidate ->
                    candidate.name == method &&
                        candidate.parameterTypes.any { type -> type == ContentValues::class.java } == hasValues
                }
                .firstOrNull { candidate -> supported(candidate.parameterTypes) }
                ?: throw RpcException(ErrorCode.INTERNAL, "provider has no usable $method overload")
            val types = overload.parameterTypes
            val inBundle = types.contains(Bundle::class.java)
            val arrays = when {
                types.count { type -> type == STRINGS } == 2 -> listOf(args.projection, args.selectionArgs)
                method == "query" -> listOf(args.projection)
                else -> listOf(args.selectionArgs)
            }
            var nextArray = 0
            var selectionPassed = false
            val values = types.mapIndexed { index, type ->
                when (type) {
                    ContentValues::class.java -> args.values
                    Uri::class.java -> uri
                    STRINGS -> arrays.getOrNull(nextArray++)
                    Bundle::class.java -> if (args.selection == null) {
                        null
                    } else {
                        Bundle().apply {
                            putString(SELECTION, args.selection)
                            putStringArray(SELECTION_ARGS, args.selectionArgs)
                        }
                    }
                    String::class.java -> when {
                        index == 0 -> CALLING_PACKAGE
                        inBundle || selectionPassed -> null
                        else -> args.selection.also { selectionPassed = true }
                    }
                    else -> when (type.name) {
                        ATTRIBUTION_SOURCE -> attributionSource(CALLING_PACKAGE)
                        CANCELLATION_SIGNAL -> null
                        else -> throw RpcException(
                            ErrorCode.INTERNAL,
                            "provider parameter ${type.name} is not supported",
                        )
                    }
                }
            }.toTypedArray()
            overload.invoke(provider, *values)
        }

    private fun callWithAttributionSource(
        provider: IContentProvider,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        val source = attributionSource(CALLING_PACKAGE)
        val overload = provider.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "call" &&
                candidate.parameterTypes.size == 5 &&
                candidate.parameterTypes[0].name == ATTRIBUTION_SOURCE
        } ?: throw RpcException(
            ErrorCode.INTERNAL,
            "provider $authority has no call(AttributionSource, ...) overload",
        )
        return overload.invoke(provider, source, authority, method, arg, extras) as Bundle?
    }

    private fun attributionSource(packageName: String): Any {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, packageName)
        return builderClass.getMethod("build").invoke(builder)!!
    }

    private fun supported(types: Array<Class<*>>): Boolean = types.all { type ->
        type == ContentValues::class.java ||
            type == Uri::class.java ||
            type == STRINGS ||
            type == Bundle::class.java ||
            type == String::class.java ||
            type.name == ATTRIBUTION_SOURCE ||
            type.name == CANCELLATION_SIGNAL
    }

    /**
     * Ends the running main process of [packageName]. Only the process dies: the system restarts
     * its services and reconnects a bound accessibility service, which a package kill or force stop
     * would leave unbound. Returns false when no such process runs.
     */
    fun endProcess(packageName: String): Boolean = mapped("end $packageName") {
        val activityManager = activityManager()
        val process = mainProcess(activityManager, packageName) ?: return@mapped false
        activityManager.killApplicationProcess(packageName, process.uid)
        true
    }

    /**
     * Whether a user-0 process running [packageName] is persistent. The system decides that when
     * it creates the process record from the OEM list.
     */
    fun isPersistent(packageName: String, uid: Int? = null): Boolean = mapped("read the process of $packageName") {
        persistentUids(activityManager(), packageName) {
            it / PER_USER_RANGE == Endpoints.USER_ID && (uid == null || it == uid)
        }.isNotEmpty()
    }

    /**
     * Drops the process records of [packageName]'s UID, persistent ones included, which neither
     * [endProcess] nor a force stop does. The system restarts a persistent process from a new record
     * that keeps the old APK path but reads the OEM list again. Returns false when the package has
     * no running process in user 0.
     */
    fun dropProcessRecords(packageName: String, uid: Int? = null): Boolean = mapped("drop the processes of $packageName") {
        val activityManager = activityManager()
        val process = packageProcesses(activityManager, packageName) {
            it / PER_USER_RANGE == Endpoints.USER_ID && (uid == null || it == uid)
        }.firstOrNull() ?: return@mapped false
        killUid(activityManager, process.uid, "tekit: replaced APK")
        true
    }

    /** Rebuilds persistent processes while their installed APK is still available. */
    fun ensureOrdinaryProcess(packageName: String, packages: Packages, allUsers: Boolean = false) =
        mapped("reset persistent processes of $packageName") {
            val uid = packages.installedPackageInfo(packageName)?.applicationInfo?.uid ?: return@mapped
            val appId = uid % PER_USER_RANGE
            val activityManager = activityManager()
            val matchesUid: (Int) -> Boolean = { candidate ->
                candidate == uid || (allUsers && candidate % PER_USER_RANGE == appId)
            }
            val persistent = persistentUids(activityManager, packageName, matchesUid)
            if (persistent.isEmpty()) return@mapped
            if (appId < FIRST_APPLICATION_UID || persistent.any { packages.packagesForUid(it) != setOf(packageName) }) {
                throw RpcException(ErrorCode.UNAVAILABLE, "$packageName has a persistent process with a shared or system UID")
            }
            persistent.forEach { killUid(activityManager, it, "tekit: reset persistent process") }
            val deadline = SystemClock.elapsedRealtime() + PROCESS_REBUILD_MS
            while (persistentUids(activityManager, packageName, matchesUid).isNotEmpty()) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "$packageName is still persistent after restarting its processes")
                }
                SystemClock.sleep(PROCESS_POLL_MS)
            }
        }

    fun killUid(uid: Int, reason: String) = mapped("kill uid $uid") {
        killUid(activityManager(), uid, reason)
    }

    /** Kills every process of [packageName]'s UID; an uninstalled package is a no-op. */
    fun killPackageUid(packages: Packages, packageName: String, reason: String) =
        mapped("kill $packageName") {
            val uid = try {
                packages.getPackageUid(packageName)
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.NOT_FOUND) return@mapped
                throw failure
            }
            killUid(activityManager(), uid, reason)
        }

    private fun killUid(activityManager: IActivityManager, uid: Int, reason: String) {
        activityManager.killUid(uid % PER_USER_RANGE, uid / PER_USER_RANGE, reason)
    }

    private fun persistentUids(
        activityManager: IActivityManager,
        packageName: String,
        matchesUid: (Int) -> Boolean,
    ): Set<Int> {
        // The field is public but hidden, so the SDK stubs do not have it.
        val flags = ActivityManager.RunningAppProcessInfo::class.java.getField("flags")
        return packageProcesses(activityManager, packageName, matchesUid)
            .filter { flags.getInt(it) and FLAG_PERSISTENT != 0 }
            .map { it.uid }
            .toSet()
    }

    private fun mainProcess(
        activityManager: IActivityManager,
        packageName: String,
    ): ActivityManager.RunningAppProcessInfo? =
        packageProcesses(activityManager, packageName) { it / PER_USER_RANGE == Endpoints.USER_ID }
            .firstOrNull { it.processName == packageName }

    private fun packageProcesses(
        activityManager: IActivityManager,
        packageName: String,
        matchesUid: (Int) -> Boolean,
    ): Sequence<ActivityManager.RunningAppProcessInfo> =
        activityManager.runningAppProcesses.orEmpty().asSequence().filter {
            matchesUid(it.uid) && (it.processName == packageName || it.pkgList?.contains(packageName) == true)
        }

    private fun activityManager(): IActivityManager =
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity manager is unavailable")

    /** Unwraps reflection targets and maps every provider failure exactly once. */
    private inline fun <T> mapped(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw mapFailure(failure.targetException ?: failure, what)
    } catch (failure: SecurityException) {
        throw mapFailure(failure, what)
    } catch (failure: RemoteException) {
        throw mapFailure(failure, what)
    } catch (failure: FileNotFoundException) {
        throw mapFailure(failure, what)
    } catch (failure: ReflectiveOperationException) {
        throw mapFailure(failure, what)
    } catch (failure: LinkageError) {
        throw mapFailure(failure, what)
    } catch (failure: RuntimeException) {
        throw mapFailure(failure, what)
    }

    private fun mapFailure(failure: Throwable, what: String): RpcException {
        if (failure is RpcException) {
            return failure
        }
        val code = when (failure) {
            is SecurityException -> ErrorCode.PERMISSION_DENIED
            is RemoteException -> ErrorCode.UNAVAILABLE
            is FileNotFoundException -> ErrorCode.UNAVAILABLE
            is IllegalArgumentException -> ErrorCode.BAD_REQUEST
            else -> ErrorCode.INTERNAL
        }
        return RpcException(code, "could not $what: ${failure.describe()}", failure)
    }

    private companion object {
        const val CALLING_PACKAGE = "android"
        const val ATTRIBUTION_SOURCE = "android.content.AttributionSource"
        const val CANCELLATION_SIGNAL = "android.os.ICancellationSignal"
        const val SELECTION = "android:query-arg-sql-selection"
        const val SELECTION_ARGS = "android:query-arg-sql-selection-args"
        const val OPEN_TIMEOUT_MS = 2_000L

        /** ActivityManager.RunningAppProcessInfo.FLAG_PERSISTENT, hidden. */
        const val FLAG_PERSISTENT = 1 shl 1

        /** UserHandle.PER_USER_RANGE, hidden. */
        const val PER_USER_RANGE = 100_000
        const val FIRST_APPLICATION_UID = 10_000
        const val PROCESS_REBUILD_MS = 5_000L
        const val PROCESS_POLL_MS = 100L
        const val OPEN_RETRY_DELAY_MS = 200L
        val STRINGS: Class<*> = Array<String>::class.java
    }
}
