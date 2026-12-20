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

/** Serves the installed App bridges on a disposable Android 9 emulator. */
internal object PrimaryHandshakeSmoke {
    fun verify(client: ProviderClient, userId: Int, bothUsers: Boolean) {
        val targets = daemonBridgeTargets(userId)
        val primaryBinding = AtomicReference<PrimaryBinding?>()
        val firstSession = CompletableDeferred<PrimaryBinding>()
        fun session() = primaryBinding.get()?.session
        val companionSession = AtomicReference<AppSession?>()
        val firstCompanion = CompletableDeferred<AppSession>()
        val handshakeObserved = CompletableDeferred<Unit>()
        val handlerFailure = AtomicReference<IllegalStateException?>()
        val calls = CopyOnWriteArrayList<String>()
        fun recordQuery(call: String) {
            // Both users can query the same server once the Primary handshake is complete.
            if (!bothUsers || !handshakeObserved.isCompleted) calls += call
        }
        val lifecycle = Lifecycle().apply { startServing() }
        val handlers = Handlers { method, failure ->
            val error = IllegalStateException("Primary handshake smoke failed in $method", failure)
            handlerFailure.compareAndSet(null, error)
            handshakeObserved.completeExceptionally(error)
        }.apply {
            registerDaemonQueries(
                state = {
                    recordQuery(READ_LIFECYCLE)
                    lifecycle.state
                },
                session = {
                    recordQuery(READ_STATUS_SESSION)
                    session()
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
                if (bothUsers) handshakeObserved.complete(Unit)
                PermissionSnapshot(accessibility = false)
            }
            on(Methods.CompanionSetup) {
                check(lifecycle.state == DaemonState.EXCLUSIVE) { "Setup ran without the exclusive gate" }
                calls += Methods.CompanionSetup.name
                val error = RpcError(ErrorCode.UNAVAILABLE, "Companion setup is simulated by the emulator fixture")
                if (!bothUsers) handshakeObserved.complete(Unit)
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
            session = ::session,
            companionSession = companionSession::get,
            firstSession = firstSession,
            exclusive = { method -> lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS) },
        )
        val bridgeScope = CoroutineScope(Dispatchers.IO)
        val bridge = AppBridge(
            providers = client,
            daemon = server.asBinder(),
            scope = bridgeScope,
            appUserId = targets.primaryUserId,
            onAttached = { attached ->
                val binding = PrimaryBinding(attached)
                primaryBinding.set(binding)
                firstSession.complete(binding)
            },
            onDetached = { primaryBinding.set(null) },
        )
        val companionBridge = if (bothUsers) {
            AppBridge(
                providers = client,
                daemon = server.asBinder(),
                scope = bridgeScope,
                appUserId = targets.companionUserId,
                onAttached = { attached ->
                    companionSession.set(attached)
                    firstCompanion.complete(attached)
                },
                onDetached = { companionSession.set(null) },
            )
        } else null
        try {
            bridge.start()
            val completed = runBlocking {
                withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                    val binding = firstSession.await()
                    val attached = binding.session
                    check(
                        attached.userId == userId && attached.appUid / Endpoints.USER_ID_RANGE == userId &&
                            attached.packageName == Endpoints.APP_PACKAGE && attached.versionCode == DaemonVersion.code &&
                            attached.versionName == DaemonVersion.name,
                    ) { "Unexpected Primary identity in the bridge reply for user $userId" }
                    handshakeObserved.await()
                    if (companionBridge != null) {
                        companionBridge.start()
                        val companion = firstCompanion.await()
                        check(primaryBinding.get() === binding && companionSession.get() === companion) {
                            "An App attachment changed before both sessions were published"
                        }
                        verifyUsers(attached, companion)
                        companionBridge.stop()
                        check(companionSession.get() == null && primaryBinding.get() === binding) {
                            "Stopping the Companion bridge did not leave only the Primary binding"
                        }
                    }
                    // Join the reply workers so any setup gate closes and its Binder reply is sent.
                    serverJob.complete()
                    serverJob.join()
                    check(!serverJob.isCancelled) { "The Primary handshake RPC scope failed" }
                    handlerFailure.get()?.let { throw it }
                    check(calls == expectedCalls || (bothUsers && calls == handshakeCalls)) {
                        "Unexpected Primary handshake order $calls"
                    }
                    check(primaryBinding.get() === binding && lifecycle.state == DaemonState.SERVING) {
                        "Primary attachment or lifecycle changed during the handshake"
                    }
                    true
                }
            }
            val target = if (bothUsers) "both App bridges" else "Primary readiness in user $userId"
            check(completed == true) { "Timed out waiting for $target after calls $calls" }
        } finally {
            companionBridge?.stop()
            bridge.stop()
            bridgeScope.cancel()
            serverJob.cancel()
        }
        check(primaryBinding.get() == null) { "Stopping the Primary bridge did not withdraw the binding" }
        check(companionSession.get() == null) { "Stopping the Companion bridge did not withdraw the session" }
    }

    private fun verifyUsers(primary: AppSession, companion: AppSession) {
        check(companion.userId == Endpoints.USER_ID && companion.appUid / Endpoints.USER_ID_RANGE == Endpoints.USER_ID) {
            "Unexpected Companion identity in the bridge reply for user ${companion.userId}"
        }
        check(
            primary.appUid != companion.appUid &&
                primary.appUid % Endpoints.USER_ID_RANGE == companion.appUid % Endpoints.USER_ID_RANGE,
        ) {
            "Bridge replies did not identify the same app ID in two users"
        }
        check(
            companion.packageName == primary.packageName && companion.sourceDir == primary.sourceDir &&
                companion.versionCode == primary.versionCode && companion.versionName == primary.versionName &&
                companion.signature == primary.signature && companion.md5 == primary.md5 && companion.size == primary.size,
        ) { "Primary and Companion did not report the same installed APK" }

        val primaryCaller = checkNotNull(SessionAccess.caller(primary.appUid, primary, companion)) {
            "The attached Primary UID has no caller role"
        }
        val companionCaller = checkNotNull(SessionAccess.caller(companion.appUid, primary, companion)) {
            "The attached Companion UID has no caller role"
        }
        check(primaryCaller.role == CallerRole.PRIMARY && primaryCaller.attachment === primary) {
            "The attached Primary UID did not resolve to the Primary session"
        }
        check(companionCaller.role == CallerRole.COMPANION && companionCaller.attachment === companion) {
            "The attached Companion UID did not resolve to the Companion session"
        }
        check(
            listOf(Methods.SystemHello.name, Methods.SystemStatus.name).all {
                SessionAccess.allows(companionCaller.role, it)
            },
        ) { "The attached Companion cannot query the daemon lifecycle" }
        check(
            listOf(Methods.SystemPolicy.name, Methods.SystemPermissions.name, Methods.CompanionSetup.name).all {
                SessionAccess.allows(primaryCaller.role, it) && !SessionAccess.allows(companionCaller.role, it)
            },
        ) { "Primary handshake handlers were not restricted to the Primary session" }
    }

    private const val TAG = "PrimaryHandshakeSmoke"
    private const val HANDSHAKE_TIMEOUT_MS = 30_000L
    private const val READ_LIFECYCLE = "read lifecycle state"
    private const val READ_STATUS_SESSION = "read status session"
    private val handshakeCalls = listOf(
        READ_LIFECYCLE, // system.hello
        READ_STATUS_SESSION, READ_LIFECYCLE, // system.status
        Methods.SystemPolicy.name,
        Methods.SystemPermissions.name,
    )
    private val expectedCalls = handshakeCalls + Methods.CompanionSetup.name
    private val unsupportedLog = FrameCodec.encode(
        Frame.Failure(0, RpcError(ErrorCode.UNKNOWN_METHOD, "Primary handshake smoke does not serve logs")),
    )
}
