package app.tekit.daemon

import android.os.RemoteException
import android.util.Log
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Serves the installed Primary's handshake on a disposable Android 9 emulator. */
internal object PrimaryHandshakeSmoke {
    fun verify(client: ProviderClient, userId: Int) {
        val session = AtomicReference<AppSession?>()
        val firstSession = CompletableDeferred<AppSession>()
        val setupObserved = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<String>()
        val lifecycle = Lifecycle().apply { startServing() }
        val handlers = Handlers { method, failure ->
            setupObserved.completeExceptionally(
                IllegalStateException("Primary handshake smoke failed in $method", failure),
            )
        }.apply {
            registerDaemonQueries(
                state = {
                    calls += READ_LIFECYCLE
                    lifecycle.state
                },
                session = {
                    calls += READ_STATUS_SESSION
                    session.get()
                },
                cgroupDetached = { false },
                lastError = { null },
            )
            on(Methods.SystemPolicy) { policy ->
                check(!policy.autoActivation) { "Expected the host to disable Primary automatic activation" }
                calls += Methods.SystemPolicy.name
            }
            on(Methods.SystemPermissions) {
                calls += Methods.SystemPermissions.name
                PermissionSnapshot(accessibility = false)
            }
            on(Methods.CompanionSetup) {
                check(lifecycle.state == DaemonState.EXCLUSIVE) { "Setup ran without the exclusive gate" }
                calls += Methods.CompanionSetup.name
                val error = RpcError(ErrorCode.UNAVAILABLE, "Companion setup is simulated by the emulator fixture")
                setupObserved.complete(Unit)
                CompanionSetupResult(listOf(CompanionSetupFailure(error)))
            }
        }
        val serverJob = Job()
        val server = DaemonServer(
            scope = CoroutineScope(Dispatchers.IO + serverJob),
            handlers = handlers,
            fileHandlers = FileHandlers(),
            openSnapshot = {
                throw RpcException(ErrorCode.UNKNOWN_METHOD, "Primary handshake smoke does not serve snapshots")
            },
            logs = LogStreamStarter { _, sink, callback ->
                try {
                    sink.close()
                } catch (failure: IOException) {
                    Log.w(TAG, "Could not close a rejected log sink", failure)
                }
                try {
                    callback.onFrame(unsupportedLog)
                } catch (failure: RemoteException) {
                    Log.w(TAG, "Could not deliver the log stream rejection", failure)
                }
            },
            session = session::get,
            companionSession = { null },
            firstSession = firstSession,
            exclusive = { method -> lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS) },
        )
        val bridgeScope = CoroutineScope(Dispatchers.IO)
        val bridge = AppBridge(
            providers = client,
            daemon = server.asBinder(),
            scope = bridgeScope,
            providerUserId = userId,
            expectedUserId = userId,
            onAttached = { attached ->
                session.set(attached)
                firstSession.complete(attached)
            },
            onDetached = { session.set(null) },
        )
        try {
            bridge.start()
            val completed = runBlocking {
                withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                    val attached = firstSession.await()
                    check(
                        attached.userId == userId && attached.appUid / Endpoints.USER_ID_RANGE == userId &&
                            attached.packageName == Endpoints.APP_PACKAGE && attached.versionCode == DaemonVersion.code &&
                            attached.versionName == DaemonVersion.name,
                    ) { "Unexpected Primary identity in the bridge reply for user $userId" }
                    setupObserved.await()
                    // Join the setup worker so its exclusive gate closes and its Binder reply is sent.
                    serverJob.complete()
                    serverJob.join()
                    check(!serverJob.isCancelled) { "The Primary handshake RPC scope failed" }
                    check(calls == expectedCalls) { "Unexpected Primary handshake order $calls" }
                    check(session.get() === attached && lifecycle.state == DaemonState.SERVING) {
                        "Primary attachment or lifecycle changed during the handshake"
                    }
                    true
                }
            }
            check(completed == true) { "Timed out waiting for Primary readiness in user $userId after calls $calls" }
        } finally {
            bridge.stop()
            bridgeScope.cancel()
            serverJob.cancel()
        }
    }

    private const val TAG = "PrimaryHandshakeSmoke"
    private const val HANDSHAKE_TIMEOUT_MS = 30_000L
    private const val READ_LIFECYCLE = "read lifecycle state"
    private const val READ_STATUS_SESSION = "read status session"
    private val expectedCalls = listOf(
        READ_LIFECYCLE, // system.hello
        READ_STATUS_SESSION, READ_LIFECYCLE, // system.status
        Methods.SystemPolicy.name,
        Methods.SystemPermissions.name,
        Methods.CompanionSetup.name,
    )
    private val unsupportedLog = FrameCodec.encode(
        Frame.Failure(0, RpcError(ErrorCode.UNKNOWN_METHOD, "Primary handshake smoke does not serve logs")),
    )
}
