package app.tekit.daemon.core.mdm

import android.app.ContentProviderHolder
import android.app.IActivityManager
import android.content.IContentProvider
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Process
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * The OEM login identity, read from the login provider's asset on every call: teksystemd keeps no
 * copy, so a login-user switch is visible immediately.
 *
 * The provider is opened through the external-provider handle. The system Context from
 * `ActivityThread.systemMain()` has no ActivityManager ProcessRecord, so `context.contentResolver`
 * is rejected. After a boot or a user switch the provider may still be starting, so acquisition
 * retries briefly before reporting the read unavailable.
 */
internal object IflyLogin {
    suspend fun read(): IflyLoginState {
        val text = withProvider { provider -> readFile(provider) }
        val state = parseLoginState(text)
        if (!state.loggedIn) {
            Log.w(TAG, "the OEM login file does not describe a logged-in user")
        }
        return state
    }

    private suspend fun <T> withProvider(block: (IContentProvider) -> T): T {
        val activityManager = activityManager()
        val deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS
        while (true) {
            val token = Binder()
            val holder = try {
                contentProvider(activityManager, token)
            } catch (failure: SecurityException) {
                throw RpcException(
                    ErrorCode.PERMISSION_DENIED,
                    "the OEM login provider denied access: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "could not open the OEM login provider: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not open the OEM login provider: ${failure.describe()}",
                    failure,
                )
            }
            if (holder != null) {
                try {
                    val provider = holder.provider
                    if (provider != null) {
                        return mapProviderErrors { block(provider) }
                    }
                } finally {
                    removeContentProviderExternal(activityManager, token)
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the OEM login provider is not available")
            }
            delay(RETRY_MS)
        }
    }

    private fun contentProvider(
        activityManager: IActivityManager,
        token: Binder,
    ): ContentProviderHolder? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        activityManager.getContentProviderExternal(
            Endpoints.IFLYLOGIN_AUTHORITY,
            Endpoints.USER_ID,
            token,
            CALLING_PACKAGE,
        )
    } else {
        activityManager.getContentProviderExternal(Endpoints.IFLYLOGIN_AUTHORITY, Endpoints.USER_ID, token)
    }

    private fun removeContentProviderExternal(activityManager: IActivityManager, token: Binder) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activityManager.removeContentProviderExternalAsUser(
                    Endpoints.IFLYLOGIN_AUTHORITY,
                    token,
                    Endpoints.USER_ID,
                )
            } else {
                activityManager.removeContentProviderExternal(Endpoints.IFLYLOGIN_AUTHORITY, token)
            }
        } catch (failure: RemoteException) {
            // The provider may already be gone; there is no local resource left to release.
        } catch (failure: RuntimeException) {
            // Same as above.
        }
    }

    private fun <T> mapProviderErrors(block: () -> T): T = try {
        block()
    } catch (failure: SecurityException) {
        throw RpcException(
            ErrorCode.PERMISSION_DENIED,
            "the OEM login provider denied access: ${failure.describe()}",
            failure,
        )
    } catch (failure: FileNotFoundException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "the OEM login file is absent", failure)
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "the OEM login read failed: ${failure.describe()}", failure)
    } catch (failure: IOException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "could not read the OEM login file: ${failure.describe()}", failure)
    } catch (failure: RuntimeException) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "could not read the OEM login file: ${failure.describe()}",
            failure,
        )
    }

    private fun readFile(provider: IContentProvider): String {
        val descriptor = openAssetFile(provider)
        return descriptor.use { file ->
            file.createInputStream().use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(READ_BUFFER_BYTES)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) {
                        break
                    }
                    total += read
                    if (total > MAX_LOGIN_BYTES) {
                        throw RpcException(
                            ErrorCode.IO_ERROR,
                            "the OEM login file exceeds $MAX_LOGIN_BYTES bytes",
                        )
                    }
                    output.write(buffer, 0, read)
                }
                output.toByteArray().toString(Charsets.UTF_8)
            }
        }
    }

    /**
     * `IContentProvider.openAssetFile` is hidden API whose first parameter is a calling package
     * string on Android 9/10 and an `AttributionSource` on Android 12+. It is invoked reflectively
     * against the runtime provider proxy so both shapes work; the cancellation signal stays null
     * because the read is bounded and synchronous.
     */
    private fun openAssetFile(provider: IContentProvider): AssetFileDescriptor {
        val method = provider.javaClass.methods.firstOrNull { candidate ->
            candidate.name == OPEN_ASSET_FILE &&
                candidate.parameterTypes.size == 4 &&
                (candidate.parameterTypes[0] == String::class.java ||
                    candidate.parameterTypes[0].name == ATTRIBUTION_SOURCE_CLASS)
        } ?: throw RpcException(
            ErrorCode.INTERNAL,
            "the OEM login provider interface has no openAssetFile",
        )
        val caller: Any = try {
            if (method.parameterTypes[0] == String::class.java) {
                CALLING_PACKAGE
            } else {
                attributionSource()
            }
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not build the OEM login calling identity: ${failure.describe()}",
                failure,
            )
        }
        val result = try {
            method.invoke(provider, caller, Uri.parse(Endpoints.IFLYLOGIN_URI), FILE_MODE, null)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException ?: failure
        } catch (failure: IllegalAccessException) {
            throw RpcException(ErrorCode.INTERNAL, "the OEM login provider is not accessible", failure)
        }
        return result as? AssetFileDescriptor
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the OEM login file is absent")
    }

    private fun attributionSource(): Any {
        val builderClass = Class.forName(ATTRIBUTION_SOURCE_BUILDER_CLASS)
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, CALLING_PACKAGE)
        return builderClass.getMethod("build").invoke(builder)
            ?: throw RpcException(ErrorCode.INTERNAL, "the OEM login calling identity is null")
    }

    private fun activityManager(): IActivityManager =
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw RpcException(ErrorCode.INTERNAL, "activity manager is unavailable")

    private const val CALLING_PACKAGE = "android"
    private const val OPEN_ASSET_FILE = "openAssetFile"
    private const val FILE_MODE = "r"
    private const val ATTRIBUTION_SOURCE_CLASS = "android.content.AttributionSource"
    private const val ATTRIBUTION_SOURCE_BUILDER_CLASS = "android.content.AttributionSource\$Builder"
    private const val TAG = "teksystemd-iflylogin"
    private const val ACQUIRE_TIMEOUT_MS = 2_000L
    private const val RETRY_MS = 200L
    private const val MAX_LOGIN_BYTES = 1 shl 20
    private const val READ_BUFFER_BYTES = 8 * 1024
}

/**
 * The provider serves an OEM file, not a strict wire format, so it is decoded leniently at this
 * boundary and normalised into the strict [IflyLoginState]. Missing, blank or `"0"` identities and
 * absent school/class fields mean "not logged in". A file that is not JSON, or whose `userInfo` /
 * `classInfo` have the wrong shape, is a PROTOCOL failure: reporting it as "not logged in" would
 * hide what the provider actually returned.
 */
internal fun parseLoginState(json: String): IflyLoginState = try {
    val userInfo = LOGIN_JSON.parseToJsonElement(json).jsonObject["userInfo"]?.jsonObject
    val classInfo = userInfo?.get("classInfo")?.jsonArray?.firstOrNull()?.jsonObject
    val userId = userInfo?.get("id").text()
    val schoolId = classInfo?.get("schoolId").text()
    val classId = classInfo?.get("id").text()
    if (userId.isNullOrBlank() || userId == "0" || schoolId.isNullOrBlank() || classId.isNullOrBlank()) {
        IflyLoginState()
    } else {
        IflyLoginState(userId = userId, schoolId = schoolId, classId = classId)
    }
} catch (failure: IllegalArgumentException) {
    throw RpcException(ErrorCode.PROTOCOL, "the OEM login file is unreadable: ${failure.describe()}", failure)
}

private val LOGIN_JSON = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull
