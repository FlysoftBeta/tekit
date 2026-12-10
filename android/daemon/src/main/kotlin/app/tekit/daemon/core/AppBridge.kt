package app.tekit.daemon.core

import android.app.IActivityManager
import android.content.IContentProvider
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.bridge.ISystemdCallback
import app.tekit.bridge.ISystemdService
import app.tekit.daemon.common.Framework
import app.tekit.daemon.core.deploy.Updater
import app.tekit.daemon.core.device.ProviderCall
import app.tekit.daemon.core.log.LogStore
import app.tekit.daemon.core.mdm.AppListSync
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodeParams
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * Pushes teksystemd's binder into the App through the exported bridge provider. The App is
 * installed after teksystemd has started during bootstrap, and instrumentation/tests restart it, so
 * attachment is a loop: while no App answers it looks the provider up every [RETRY_MS]; once
 * attached it waits for that provider binder to die, or for [reattach], and attaches again.
 */
internal class AppBridge(
    private val scope: CoroutineScope,
    private val handlers: Handlers,
    private val appList: AppListSync,
    private val updater: Updater,
    private val logStore: LogStore,
) {
    /** One attachment: the App's provider binder and the uid it runs as. */
    private class Attachment(val binder: IBinder, val uid: Int) : IBinder.DeathRecipient {
        val gone = CompletableDeferred<Unit>()

        override fun binderDied() {
            gone.complete(Unit)
        }
    }

    private val replies = AsyncReplies(scope)
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val service = object : ISystemdService.Stub() {
        // A synchronous reply cannot wait for a coroutine, so this holds its binder thread for the
        // whole method. The App releases that predate callAsync (the old App polling a newly
        // deployed daemon) only know this call.
        override fun call(method: String?, paramsJson: String?): String {
            callerFailure()?.let { return FrameCodec.encode(it) }
            return FrameCodec.encode(runBlocking { dispatch(method, paramsJson) })
        }

        override fun callAsync(method: String?, paramsJson: String?, callback: ISystemdCallback?) {
            val denied = callerFailure()
            replies.reply(callback) { denied ?: dispatch(method, paramsJson) }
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

        override fun logOpen(paramsJson: String?, file: Array<ParcelFileDescriptor?>?): String {
            callerFailure()?.let { return FrameCodec.encode(it) }
            if (file == null || file.size != 1) {
                return FrameCodec.encode(
                    Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "the file array must hold one descriptor")),
                )
            }
            val frame = try {
                val params = Methods.SystemdLogOpen.decodeParams(parseParams(paramsJson))
                file[0] = logStore.openFile(params.id, params.kind)
                Frame.Response(0, JsonNull)
            } catch (failure: RpcException) {
                Frame.Failure(0, failure.toError())
            }
            return FrameCodec.encode(frame)
        }

        override fun appListPlan(list: ParcelFileDescriptor?, callback: ISystemdCallback?) {
            withStream(list, callback, Methods.SystemdAppListPlan.name) { input ->
                encodeJson(Methods.SystemdAppListPlan.result, appList.plan(input))
            }
        }

        override fun appListApply(list: ParcelFileDescriptor?, paramsJson: String?, callback: ISystemdCallback?) {
            withStream(list, callback, Methods.SystemdAppListApply.name) { input ->
                val params = Methods.SystemdAppListApply.decodeParams(parseParams(paramsJson))
                encodeJson(Methods.SystemdAppListApply.result, appList.apply(input, params))
            }
        }

        override fun updateWrite(paramsJson: String?, file: ParcelFileDescriptor?, callback: ISystemdCallback?) {
            withStream(file, callback, Methods.SystemdUpdateWrite.name) { input ->
                val params = Methods.SystemdUpdateWrite.decodeParams(parseParams(paramsJson))
                encodeJson(Methods.SystemdUpdateWrite.result, updater.write(params, input))
            }
        }

        /** Runs [block] on the descriptor's stream; the executing coroutine closes the descriptor. */
        private fun withStream(
            descriptor: ParcelFileDescriptor?,
            callback: ISystemdCallback?,
            method: String,
            block: suspend (InputStream) -> JsonElement,
        ) {
            val denied = callerFailure()
            replies.reply(callback, onDone = { descriptor?.close() }) {
                when {
                    denied != null -> denied
                    descriptor == null -> Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "the file descriptor is required"))
                    else -> handlers.guard(0, method) {
                        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { block(it) }
                    }
                }
            }
        }

        private suspend fun dispatch(method: String?, paramsJson: String?): Frame {
            if (method == null || paramsJson == null) {
                return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "method and params JSON are required"))
            }
            val params = try {
                parseParams(paramsJson)
            } catch (failure: RpcException) {
                return Frame.Failure(0, failure.toError())
            }
            return handlers.dispatch(0, method, params)
        }

        private fun parseParams(paramsJson: String?): JsonElement {
            if (paramsJson == null) throw RpcException(ErrorCode.BAD_REQUEST, "params JSON is required")
            return try {
                WireJson.json.parseToJsonElement(paramsJson)
            } catch (failure: IllegalArgumentException) {
                throw RpcException(ErrorCode.BAD_REQUEST, "invalid params JSON: ${failure.describe()}", failure)
            }
        }

        private fun callerFailure(): Frame.Failure? {
            val expected = attachment?.takeUnless { it.gone.isCompleted }?.uid
            if (expected != null && Binder.getCallingUid() == expected) return null
            return Frame.Failure(0, RpcError(ErrorCode.PERMISSION_DENIED, "only the App may call teksystemd"))
        }
    }

    @Volatile
    private var attachment: Attachment? = null

    fun start() {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val attached = try {
                    attach()
                } catch (failure: RpcException) {
                    Log.d(TAG, "App bridge attach pending: ${failure.describe()}")
                    null
                } catch (failure: RuntimeException) {
                    // Provider/binder internals may throw non-RPC failures while the App restarts.
                    Log.d(TAG, "App bridge attach failed: ${failure.describe()}")
                    null
                }
                if (attached == null) {
                    withTimeoutOrNull(RETRY_MS) { kick.receive() }
                    continue
                }
                select {
                    attached.gone.onAwait { Log.i(TAG, "the App went away; attaching again") }
                    kick.onReceive { Log.i(TAG, "attaching to the App again") }
                }
            }
        }
    }

    /** Pushes this instance's binder again: another instance may have replaced it in the App. */
    fun reattach() {
        kick.trySend(Unit)
    }

    private fun attach(): Attachment {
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
            val next = Attachment(contentProvider.asBinder(), requiredUid)
            try {
                next.binder.linkToDeath(next, 0)
            } catch (failure: RemoteException) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the App died while attaching", failure)
            }
            val extras = Bundle().apply { putBinder(Endpoints.BRIDGE_EXTRA_BINDER, service) }
            try {
                ProviderCall.attach(contentProvider, CALLING_PACKAGE, authority, extras)
            } catch (failure: Throwable) {
                next.binder.unlinkToDeath(next, 0)
                throw failure
            }
            attachment?.let { previous -> previous.binder.unlinkToDeath(previous, 0) }
            attachment = next
            Log.i(TAG, "attached to the App (uid $requiredUid)")
            return next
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
