package app.tekit.daemon

import android.os.Process
import app.tekit.bridge.IDaemonCallback
import app.tekit.daemon.companion.CompanionSessionIdentity
import app.tekit.daemon.companion.CompanionSetupFlow
import app.tekit.daemon.companion.CompanionSetupJournalCodec
import app.tekit.daemon.companion.CompanionSetupState
import app.tekit.daemon.companion.CompanionSetupSteps
import app.tekit.daemon.companion.PostInstallReadings
import app.tekit.daemon.companion.PrivateDnsState
import app.tekit.daemon.companion.postInstallProblems
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.decodeResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Calls the Binder stub directly and exercises setup with in-memory steps. */
internal object DaemonSetupSmoke {
    fun verify(lifecycle: Lifecycle) = runBlocking {
        val uid = Process.myUid()
        val caller = object : DaemonCaller { override val appUid = uid }
        var primary: DaemonCaller? = null
        var companion: DaemonCaller? = null
        var rotatePrimary = false
        var gateCalls = 0
        var setupCalls = 0
        val steps = InMemorySteps()
        val handlers = Handlers { method, failure ->
            throw AssertionError("Unexpected handler failure for $method", failure)
        }.apply {
            on(Methods.CompanionSetup) {
                check(lifecycle.state == DaemonState.EXCLUSIVE) { "Setup ran without the exclusive gate" }
                setupCalls += 1
                CompanionSetupFlow(steps).run()
            }
        }
        val server = DaemonServer(
            scope = this,
            handlers = handlers,
            fileHandlers = FileHandlers(),
            openSnapshot = { error("Setup smoke does not serve task snapshots") },
            logs = LogStreamStarter { _, sink, _ ->
                sink.close()
                error("Setup smoke does not serve logs")
            },
            session = { primary },
            companionSession = { companion },
            firstSession = Job().apply { complete() },
            exclusive = { method ->
                gateCalls += 1
                val gate = lifecycle.exclusive(method, 0)
                if (rotatePrimary) {
                    primary = object : DaemonCaller { override val appUid = uid }
                }
                gate
            },
        )

        suspend fun callSetup(): Frame {
            val reply = CompletableDeferred<String>()
            server.call(Methods.CompanionSetup.name, "{}", object : IDaemonCallback.Stub() {
                override fun onFrame(frame: String) {
                    reply.complete(frame)
                }
            })
            val frame = FrameCodec.decode(withTimeout(2_000L) { reply.await() })
            check(lifecycle.state == DaemonState.SERVING) { "Setup leaked the exclusive gate" }
            return frame
        }

        callSetup().requireFailure(ErrorCode.PERMISSION_DENIED)
        companion = caller
        callSetup().requireFailure(ErrorCode.PERMISSION_DENIED)
        check(gateCalls == 0 && setupCalls == 0) { "An unauthorized call reached the setup gate or handler" }

        companion = null
        primary = caller
        rotatePrimary = true
        callSetup().requireFailure(ErrorCode.PERMISSION_DENIED)
        check(gateCalls == 1 && setupCalls == 0) { "The replaced Primary call reached the setup handler" }

        rotatePrimary = false
        val partial = callSetup().setupResult()
        check(partial.installationConfirmed) { "Missing Companion attachment lost the package readback" }
        val missing = partial.failures.single().error
        check(missing == RpcError(ErrorCode.INTERNAL, "apply the main ensure policy: $ATTACHMENT_UNAVAILABLE")) {
            "Expected a setup failure for the missing Companion attachment, got $missing"
        }
        check(steps.journalWrites == 1 && steps.journal == null && steps.verifiedRows == 0) {
            "The failed setup must clear its journal and skip row verification"
        }

        steps.companionIdentity = EXPECTED_COMPANION
        val retry = callSetup().setupResult()
        check(retry.installationConfirmed && retry.failures.isEmpty()) { "Setup retry failed with ${retry.failures}" }
        check(setupCalls == 2 && steps.journalWrites == 2 && steps.journal == null && steps.verifiedRows == 1) {
            "The setup retry must verify the row and clear its journal"
        }
    }

    private fun Frame.requireFailure(code: ErrorCode) {
        check(this is Frame.Failure && error.code == code) { "Expected $code, got $this" }
    }

    private fun Frame.setupResult(): CompanionSetupResult {
        check(this is Frame.Response) { "Expected a setup result, got $this" }
        return Methods.CompanionSetup.decodeResult(result)
    }

    private class InMemorySteps : CompanionSetupSteps {
        var companionIdentity: CompanionSessionIdentity? = null
        var journal: String? = null
            private set
        var journalWrites = 0
            private set
        var verifiedRows = 0
            private set

        override fun stopEnsure() = Unit
        override fun hasRecordedPolicy() = true
        override fun readPreviousJournal() = journal
        override fun checkRecoverySafety(state: CompanionSetupState) = Unit

        override fun clearJournal() {
            journal = null
        }

        override fun captureState() = CompanionSetupState(PrivateDnsState("off", null), null)

        override fun writeJournal(state: CompanionSetupState) {
            check(journal == null) { "Setup tried to overwrite its journal" }
            journal = CompanionSetupJournalCodec.encode(state)
            journalWrites += 1
        }

        override fun forceOfflineDns() = Unit
        override fun killMdmservice() = Unit
        override fun awaitMdmserviceRestart() = Unit
        override fun writeSelfRow() = Unit
        override fun mainCompanionInstalled() = true
        override fun ensureExistingInstallRegistration() = Unit
        override fun installMainCompanion() = error("Setup tried to install an existing Companion")

        override fun applyPostInstallEnsure() {
            val readings = PostInstallReadings(
                installedVersion = EXPECTED_COMPANION.versionCode.toLong(),
                accessibility = true,
                assistant = null,
                autoActivation = "0",
                companionSession = companionIdentity,
            )
            val problems = postInstallProblems(POLICY, EXPECTED_COMPANION, readings)
            if (problems.isNotEmpty()) {
                throw RpcException(ErrorCode.INTERNAL, problems.joinToString("; "))
            }
        }

        override fun verifySelfRow() {
            verifiedRows += 1
        }

        override fun restorePrivateDns(state: PrivateDnsState) = Unit
        override fun restoreMdmservice(uid: Int?) = Unit
        override fun restartEnsureIfInstalled() = Unit
    }

    private const val ATTACHMENT_UNAVAILABLE = "the expected Main User Companion attachment is unavailable"
    private val EXPECTED_COMPANION = CompanionSessionIdentity(
        packageName = Endpoints.APP_PACKAGE,
        userId = Endpoints.USER_ID,
        versionCode = 42,
        md5 = "0123456789abcdef0123456789abcdef",
    )
    private val POLICY = DevicePolicy(
        usbDebugging = false,
        allowDocumentsUi = false,
        allowBluetooth = false,
        autoActivation = false,
        alwaysRunApps = emptyList(),
    )
}
