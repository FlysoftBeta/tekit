package app.tekit.daemon

import android.os.RemoteException
import android.util.Log
import app.tekit.daemon.system.ProviderClient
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
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Serves the installed App bridges on a disposable Android 9 emulator. */
internal object PrimaryHandshakeSmoke {
    fun verify(client: ProviderClient, userId: Int, bothUsers: Boolean) {
        val targets = daemonBridgeTargets(userId)
        lateinit var sessions: DaemonAppSessions
        fun session() = sessions.primaryBinding?.session
        fun companionSession() = sessions.companionSession
        val firstPrimary = Job()
        val primaryInitialized = CompletableDeferred<Unit>()
        val primaryPublished = CompletableDeferred<PrimaryBinding>()
        val firstCompanion = CompletableDeferred<AppSession>()
        val handshakeObserved = CompletableDeferred<Unit>()
        val handlerFailure = AtomicReference<IllegalStateException?>()
        val calls = CopyOnWriteArrayList<String>()
        fun recordQuery(call: String) {
            // Queries after the Primary handshake can also come from Companion.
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
            on(Methods.CompanionInstalled) {
                val binding = sessions.primaryBinding
                    ?: throw RpcException(ErrorCode.UNAVAILABLE, "Primary is not attached")
                val installed = binding.mainPackages.isInstalledForUser(Endpoints.APP_PACKAGE)
                if (sessions.primaryBinding !== binding) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "the Primary attachment changed")
                }
                installed
            }
            on(Methods.CompanionSetup) {
                check(lifecycle.state == DaemonState.EXCLUSIVE) { "Setup ran without the exclusive gate" }
                calls += Methods.CompanionSetup.name
                if (bothUsers) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "Two-user bridge verification does not run Companion setup")
                }
                val binding = primaryPublished.await()
                primaryInitialized.await()
                val result = CompanionInstallSmoke(
                    binding = binding,
                    policyRecorded = Methods.SystemPolicy.name in calls,
                    companionSession = ::companionSession,
                ).verify()
                handshakeObserved.complete(Unit)
                result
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
            companionSession = ::companionSession,
            firstSession = firstPrimary,
            exclusive = { method -> lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS) },
        )
        val bridgeScope = CoroutineScope(Dispatchers.IO)
        sessions = DaemonAppSessions(
            providers = client,
            daemon = server.asBinder(),
            scope = bridgeScope,
            targets = targets,
            firstPrimary = firstPrimary,
            initializePrimary = {
                primaryInitialized.completeWith(runCatching {
                    check(sessions.primaryBinding == null) { "Primary binding was published before initialization" }
                })
            },
            onCompanionAttached = { attached ->
                firstCompanion.completeWith(runCatching {
                    check(firstPrimary.isCompleted && !firstPrimary.isCancelled) {
                        "Companion attached before the first Primary gate opened"
                    }
                    check(session() != null && companionSession() === attached) {
                        "The server did not have both current sessions on Companion attach"
                    }
                    attached
                })
            },
        )
        firstPrimary.invokeOnCompletion { failure ->
            primaryPublished.completeWith(runCatching {
                if (failure != null) throw failure
                check(primaryInitialized.isCompleted) { "The first Primary gate opened before initialization" }
                val binding = checkNotNull(sessions.primaryBinding) {
                    "The first Primary gate opened before the binding was published"
                }
                val attached = binding.session
                check(
                    attached.userId == userId && attached.appUid / Endpoints.USER_ID_RANGE == userId &&
                        attached.packageName == Endpoints.APP_PACKAGE && attached.versionCode == DaemonVersion.code &&
                        attached.versionName == DaemonVersion.name,
                ) { "Unexpected Primary identity in the bridge reply for user $userId" }
                binding
            })
        }
        try {
            sessions.start()
            val completed = runBlocking {
                withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                    firstPrimary.join()
                    val binding = primaryPublished.await()
                    primaryInitialized.await()
                    val attached = binding.session
                    handshakeObserved.await()
                    if (bothUsers) {
                        val companion = firstCompanion.await()
                        check(sessions.primaryBinding === binding && companionSession() === companion) {
                            "An App attachment changed before both sessions were published"
                        }
                        verifyUsers(attached, companion)
                        sessions.stopCompanion()
                        check(companionSession() == null && sessions.primaryBinding === binding) {
                            "Stopping the Companion bridge did not leave only the Primary binding"
                        }
                    } else {
                        // Keep the inert server available to the concurrent ADB shell observation.
                        delay(SHELL_OBSERVATION_WINDOW_MS)
                    }
                    // Join the reply workers so any setup gate closes and its Binder reply is sent.
                    serverJob.complete()
                    serverJob.join()
                    check(!serverJob.isCancelled) { "The Primary handshake RPC scope failed" }
                    handlerFailure.get()?.let { throw it }
                    check(calls == expectedCalls || (bothUsers && calls == handshakeCalls)) {
                        "Unexpected Primary handshake order $calls"
                    }
                    check(sessions.primaryBinding === binding && lifecycle.state == DaemonState.SERVING) {
                        "Primary attachment or lifecycle changed during the handshake"
                    }
                    if (!bothUsers) {
                        check(companionSession() == null) { "Companion attached before Main User test admin setup" }
                    }
                    true
                }
            }
            val target = if (bothUsers) "both App bridges" else "Primary readiness in user $userId"
            check(completed == true) { "Timed out waiting for $target after calls $calls" }
        } finally {
            sessions.stopCompanion()
            sessions.stopPrimary()
            bridgeScope.cancel()
            serverJob.cancel()
        }
        check(sessions.primaryBinding == null) { "Stopping the Primary bridge did not withdraw the binding" }
        check(companionSession() == null) { "Stopping the Companion bridge did not withdraw the session" }
        if (!bothUsers) {
            check(!firstCompanion.isCompleted) { "Companion attached before Main User test admin setup" }
        }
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
            listOf(
                Methods.SystemPolicy.name,
                Methods.SystemPermissions.name,
                Methods.CompanionInstalled.name,
                Methods.CompanionSetup.name,
            ).all {
                SessionAccess.allows(primaryCaller.role, it) && !SessionAccess.allows(companionCaller.role, it)
            },
        ) { "Primary handshake handlers were not restricted to the Primary session" }
    }

    private const val TAG = "PrimaryHandshakeSmoke"
    private const val HANDSHAKE_TIMEOUT_MS = 30_000L
    private const val SHELL_OBSERVATION_WINDOW_MS = 5_000L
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
