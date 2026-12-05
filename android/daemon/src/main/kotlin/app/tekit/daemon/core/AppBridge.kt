package app.tekit.daemon.core

import android.app.IActivityManager
import android.content.IContentProvider
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.ServiceManager
import android.util.Log
import app.tekit.bridge.ISystemdService
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull

/**
 * Pushes teksystemd's binder into the App through the exported bridge provider. The App is
 * installed after teksystemd has started during bootstrap, and instrumentation/tests restart it, so
 * attachment is a discovery loop: the provider binder's death is observed and the provider is looked
 * up again.
 */
internal class AppBridge(
    private val scope: CoroutineScope,
    private val handlers: Handlers,
) {
    private val mutex = Mutex()
    private val service = object : ISystemdService.Stub() {
        override fun call(method: String?, paramsJson: String?): String {
            callerFailure()?.let { return FrameCodec.encode(it) }
            if (method == null || paramsJson == null) {
                return FrameCodec.encode(
                    Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "method and params JSON are required")),
                )
            }
            val params = try {
                WireJson.json.parseToJsonElement(paramsJson)
            } catch (failure: IllegalArgumentException) {
                return FrameCodec.encode(
                    Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "invalid params JSON: ${failure.describe()}")),
                )
            }
            return FrameCodec.encode(runBlocking { handlers.dispatch(0, method, params) })
        }

        override fun openTaskSnapshot(taskId: Int, snapshot: Array<ParcelFileDescriptor?>?): String {
            callerFailure()?.let { return FrameCodec.encode(it) }
            if (snapshot == null || snapshot.size != 1) {
                return FrameCodec.encode(
                    Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "the snapshot array must hold one descriptor")),
                )
            }
            val frame = try {
                snapshot[0] = SystemTasks.openSnapshot(taskId)
                Frame.Response(0, JsonNull)
            } catch (failure: RpcException) {
                Frame.Failure(0, failure.toError())
            }
            return FrameCodec.encode(frame)
        }

        private fun callerFailure(): Frame.Failure? {
            val expected = appUid
            if (expected != null && Binder.getCallingUid() == expected) return null
            return Frame.Failure(0, RpcError(ErrorCode.PERMISSION_DENIED, "only the App may call teksystemd"))
        }
    }

    @Volatile
    private var appUid: Int? = null

    @Volatile
    private var provider: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
        provider = null
        appUid = null
    }

    fun start() {
        scope.launch(Dispatchers.IO) {
            while (true) {
                if (provider?.isBinderAlive != true) {
                    try {
                        attach()
                    } catch (failure: RpcException) {
                        Log.d(TAG, "App bridge attach pending: ${failure.describe()}")
                    } catch (failure: RuntimeException) {
                        // Provider/binder internals may throw non-RPC failures while the App restarts.
                        Log.d(TAG, "App bridge attach failed: ${failure.describe()}")
                    }
                }
                delay(RETRY_MS)
            }
        }
    }

    private suspend fun attach() = mutex.withLock {
        if (provider?.isBinderAlive == true) return@withLock
        val requiredUid = Framework.packageUid(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
        val activityManager = activityManager()
        val authority = Endpoints.BRIDGE_AUTHORITY
        val token = Binder()
        val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            activityManager.getContentProviderExternal(authority, Endpoints.USER_ID, token, "teksystemd")
        } else {
            activityManager.getContentProviderExternal(authority, Endpoints.USER_ID, token)
        } ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App bridge provider is unavailable")
        try {
            val info = holder.info
                ?: throw RpcException(ErrorCode.PROTOCOL, "the App bridge holder has no provider info")
            if (info.applicationInfo == null || info.applicationInfo.uid != requiredUid) {
                throw RpcException(ErrorCode.PROTOCOL, "the App bridge provider belongs to another UID")
            }
            val contentProvider: IContentProvider = holder.provider
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App bridge provider is null")
            val binder = contentProvider.asBinder()
            val extras = Bundle().apply { putBinder(Endpoints.BRIDGE_EXTRA_BINDER, service) }
            ProviderCall.attach(contentProvider, CALLING_PACKAGE, authority, extras)
            provider?.unlinkToDeath(deathRecipient, 0)
            binder.linkToDeath(deathRecipient, 0)
            provider = binder
            appUid = requiredUid
            Log.i(TAG, "attached to the App (uid $requiredUid)")
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activityManager.removeContentProviderExternalAsUser(authority, token, Endpoints.USER_ID)
            } else {
                activityManager.removeContentProviderExternal(authority, token)
            }
        }
    }

    private fun activityManager(): IActivityManager = checkNotNull(
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity")),
    ) { "activity manager is unavailable" }

    private companion object {
        const val TAG = "teksystemd-bridge"
        const val RETRY_MS = 1_000L
        const val CALLING_PACKAGE = "android"
    }
}
