package app.tekit.daemon

import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcError
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Attaches an inert Binder to the installed Primary and waits for its automatic setup request. */
internal object PrimaryHandshakeSmoke {
    fun verify(client: ProviderClient, userId: Int) {
        val binder = HandshakeBinder()
        val scope = CoroutineScope(Dispatchers.IO)
        val bridge = AppBridge(
            providers = client,
            daemon = binder,
            scope = scope,
            providerUserId = userId,
            expectedUserId = userId,
            onAttached = binder::publish,
            onDetached = binder::withdraw,
        )
        try {
            bridge.start()
            runBlocking { binder.awaitHandshake(userId) }
        } finally {
            bridge.stop()
            scope.cancel()
        }
    }

    private class HandshakeBinder : IDaemonService.Stub() {
        @Volatile
        private var session: AppSession? = null

        private val firstSession = CompletableDeferred<AppSession>()
        private val setupReplied = CompletableDeferred<Unit>()
        private val calls = CopyOnWriteArrayList<String>()
        private val lifecycle = Lifecycle().apply { startServing() }
        private val handlers = Handlers { method, failure ->
            Log.e(TAG, "Primary handshake smoke handler failed for $method", failure)
        }.apply {
            on(Methods.SystemHello) {
                HelloResult(DaemonVersion.productVersion, Process.myPid(), Process.myUid(), lifecycle.state)
            }
            on(Methods.SystemStatus) {
                DaemonStatus(
                    pid = Process.myPid(),
                    uid = Process.myUid(),
                    state = lifecycle.state,
                    daemonVersion = DaemonVersion.productVersion,
                    appUid = checkNotNull(session).appUid,
                    appConnected = true,
                    cgroupDetached = false,
                    lastError = null,
                )
            }
            on(Methods.SystemPolicy) { policy ->
                check(!policy.autoActivation) { "Expected the host to disable Primary automatic activation" }
            }
            on(Methods.SystemPermissions) { PermissionSnapshot(accessibility = false) }
            on(Methods.CompanionSetup) {
                val error = RpcError(ErrorCode.UNAVAILABLE, "Companion setup is simulated by the emulator fixture")
                CompanionSetupResult(listOf(CompanionSetupFailure(error)))
            }
        }
        private val dispatcher = DaemonCallDispatcher(
            handlers = handlers,
            fileHandlers = FileHandlers(),
            session = { session },
            companionSession = { null },
            firstSession = firstSession,
            exclusive = { method -> lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS) },
        )

        fun publish(attached: AppSession) {
            session = attached
            firstSession.complete(attached)
        }

        fun withdraw() {
            session = null
        }

        suspend fun awaitHandshake(userId: Int) {
            val completed = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                val attached = firstSession.await()
                check(
                    attached.userId == userId && attached.appUid / Endpoints.USER_ID_RANGE == userId &&
                        attached.packageName == Endpoints.APP_PACKAGE && attached.versionCode == DaemonVersion.code &&
                        attached.versionName == DaemonVersion.name,
                ) { "Unexpected Primary identity in the bridge reply for user $userId" }
                setupReplied.await()
                check(session === attached && lifecycle.state == DaemonState.SERVING) {
                    "Primary attachment or lifecycle changed during the handshake"
                }
                true
            }
            check(completed == true) { "Timed out waiting for Primary readiness in user $userId after calls $calls" }
        }

        override fun call(method: String?, paramsJson: String?, callback: IDaemonCallback?) {
            val callerUid = Binder.getCallingUid()
            if (method == null || method !in handshakeMethods) {
                reject(callback, emptyList())
                return
            }
            try {
                checkNotNull(callback) { "Primary called $method without a callback" }
                val frame = runBlocking {
                    dispatcher.dispatch(callerUid, method, paramsJson, emptyList(), requiresFile = false)
                }
                callback.onFrame(FrameCodec.encode(frame))
                check(frame is Frame.Response) { "Primary handshake call $method failed with $frame" }
                calls += method
                check(calls == handshakeMethods.take(calls.size)) { "Unexpected Primary handshake order $calls" }
                if (method == Methods.CompanionSetup.name) setupReplied.complete(Unit)
            } catch (failure: Exception) {
                setupReplied.completeExceptionally(failure)
            }
        }

        override fun callWithFile(
            method: String?, paramsJson: String?, file: ParcelFileDescriptor?, callback: IDaemonCallback?,
        ) = reject(callback, listOfNotNull(file))

        override fun callWithFiles(
            method: String?, paramsJson: String?, files: Array<out ParcelFileDescriptor?>?, callback: IDaemonCallback?,
        ) = reject(callback, files?.filterNotNull().orEmpty())

        override fun openTaskSnapshot(taskId: Int, snapshot: Array<out ParcelFileDescriptor?>?): String = unsupported

        override fun startLogStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) =
            reject(callback, listOfNotNull(sink))

        override fun startDmesgStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) =
            reject(callback, listOfNotNull(sink))

        override fun startLogcatDump(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) =
            reject(callback, listOfNotNull(sink))

        private fun reject(callback: IDaemonCallback?, files: List<ParcelFileDescriptor>) {
            files.forEach { file ->
                try {
                    file.close()
                } catch (failure: IOException) {
                    Log.w(TAG, "Could not close a rejected Primary descriptor", failure)
                }
            }
            try {
                callback?.onFrame(unsupported)
            } catch (failure: RemoteException) {
                Log.w(TAG, "Could not deliver fixture rejection", failure)
            }
        }
    }

    private const val TAG = "PrimaryHandshakeSmoke"
    private const val HANDSHAKE_TIMEOUT_MS = 30_000L
    private val handshakeMethods = listOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
        Methods.SystemPolicy.name,
        Methods.SystemPermissions.name,
        Methods.CompanionSetup.name,
    )
    private val unsupported = FrameCodec.encode(
        Frame.Failure(0, RpcError(ErrorCode.UNKNOWN_METHOD, "Unsupported Primary handshake fixture transaction")),
    )
}
