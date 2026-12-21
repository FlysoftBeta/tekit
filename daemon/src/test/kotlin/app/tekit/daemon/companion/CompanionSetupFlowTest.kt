package app.tekit.daemon.companion

import app.tekit.daemon.CallerRole
import app.tekit.daemon.MutatingMethods
import app.tekit.daemon.SessionAccess
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSetupFlowTest {
    @Test
    fun runsTheCalleeScheduledOrderAndRestoresInFinally() {
        val steps = FakeSteps()

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.isEmpty())
        assertTrue(result.installationConfirmed)
        assertEquals(2, steps.packageLookups)
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "capture",
                "write-journal",
                "offline-dns",
                "kill-mdmservice",
                "await-mdmservice",
                "row",
                "install",
                "post-install-ensure",
                "verify-row",
                "restore-dns",
                "restore-mdmservice",
                "clear-journal",
                "restart-ensure",
            ),
            steps.events,
        )
        assertTrue(steps.journal == null)
    }

    @Test
    fun anExistingMainInstallOnlyRegistersTheSelfRowAndWhitelist() {
        val steps = FakeSteps(initialInstalled = true)

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.isEmpty())
        assertTrue("register-existing" in steps.events)
        assertFalse("install" in steps.events)
        assertTrue(steps.events.indexOf("row") < steps.events.indexOf("register-existing"))
        assertTrue(
            steps.events.indexOf("register-existing") < steps.events.indexOf("post-install-ensure"),
        )
    }

    @Test
    fun aFailedExistingInstallRegistrationConfirmsThePackageWithAReadback() {
        val steps = FakeSteps(initialInstalled = true).apply {
            registrationFailure = RpcException(ErrorCode.INTERNAL, "whitelist write failed")
        }

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.installationConfirmed)
        assertEquals(2, steps.packageLookups)
        assertEquals(
            RpcError(ErrorCode.INTERNAL, "install or register the main Companion: whitelist write failed"),
            result.failures.single().error,
        )
        assertFalse("post-install-ensure" in steps.events)
    }

    @Test
    fun aRefreshFailureAfterInstallationStillConfirmsThePackage() {
        val steps = FakeSteps().apply {
            refreshAfterInstallFailure = RpcException(ErrorCode.INTERNAL, "catalogue refresh failed")
        }

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.installationConfirmed)
        assertEquals(2, steps.packageLookups)
        assertEquals(
            RpcError(ErrorCode.INTERNAL, "install or register the main Companion: catalogue refresh failed"),
            result.failures.single().error,
        )
        assertFalse("post-install-ensure" in steps.events)
    }

    @Test
    fun aFailedInstallWithNoPackageLeavesInstallationUnknown() {
        val steps = FakeSteps().apply {
            installFailure = RpcException(ErrorCode.TIMEOUT, "installation timed out")
        }

        val result = CompanionSetupFlow(steps).run()

        assertFalse(result.installationConfirmed)
        assertEquals(2, steps.packageLookups)
        assertEquals(
            RpcError(ErrorCode.TIMEOUT, "install or register the main Companion: installation timed out"),
            result.failures.single().error,
        )
        assertFalse("post-install-ensure" in steps.events)
    }

    @Test
    fun aPostInstallEnsureFailureStillRestoresDnsAndRestartsTheEnsure() {
        val steps = FakeSteps().apply {
            postInstallEnsureFailure = RpcException(ErrorCode.INTERNAL, "ensure pass failed")
        }

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.installationConfirmed)
        val failure = result.failures.single().error
        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertTrue(failure.message.startsWith("apply the main ensure policy: ensure pass failed"))
        assertTrue("row" in steps.events)
        assertTrue("install" in steps.events)
        assertFalse("verify-row" in steps.events)
        assertTrue("restore-dns" in steps.events)
        assertTrue("restore-mdmservice" in steps.events)
        assertTrue("restart-ensure" in steps.events)
    }

    @Test
    fun aPackageLostDuringFinalVerificationLeavesInstallationUnknown() {
        val steps = FakeSteps().apply { losePackageDuringVerification = true }

        val result = CompanionSetupFlow(steps).run()

        assertFalse(result.installationConfirmed)
        assertEquals(
            RpcError(ErrorCode.INTERNAL, "verify tekit's main-user MDM row: the main Companion is not installed"),
            result.failures.single().error,
        )
        assertTrue("post-install-ensure" in steps.events)
        assertTrue("restart-ensure" in steps.events)
    }

    @Test
    fun aMissingPolicyFailsBeforeAnyDeviceWriteOrJournalRecovery() {
        val steps = FakeSteps(recordedPolicy = false, initialJournal = PREVIOUS_JOURNAL)

        val result = CompanionSetupFlow(steps).run()

        assertFalse(result.installationConfirmed)
        assertEquals(0, steps.packageLookups)
        val failure = result.failures.single().error
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        assertTrue(
            failure.message.startsWith(
                "check the main policy is recorded: no Primary policy is recorded",
            ),
        )
        assertEquals(listOf("stop-ensure", "check-policy", "restart-ensure"), steps.events)
        assertFalse("read-journal" in steps.events)
        assertEquals(PREVIOUS_JOURNAL, steps.journal)
    }

    @Test
    fun anAlreadyConfiguredMainInstallIsIdempotent() {
        val steps = FakeSteps(initialInstalled = true)

        val first = CompanionSetupFlow(steps).run()
        val second = CompanionSetupFlow(steps).run()

        assertTrue(first.failures.isEmpty())
        assertTrue(second.failures.isEmpty())
        assertEquals(2, steps.events.count { it == "register-existing" })
        assertFalse("install" in steps.events)
    }

    @Test
    fun aRowFailureSkipsTheInstallAndStillRestoresTheForcedOfflineState() {
        val steps = FakeSteps().apply {
            rowFailure = RpcException(ErrorCode.INTERNAL, "catalogue write failed")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertTrue(failure.message.startsWith("write tekit's main-user MDM row: catalogue write failed"))
        assertFalse("install" in steps.events)
        assertFalse("register-existing" in steps.events)
        assertFalse("post-install-ensure" in steps.events)
        assertFalse("verify-row" in steps.events)
        assertTrue("restore-dns" in steps.events)
        assertTrue("restore-mdmservice" in steps.events)
        assertTrue("restart-ensure" in steps.events)
    }

    @Test
    fun aDnsRestoreFailureKeepsTheJournalAndDefersServiceRestoration() {
        val steps = FakeSteps().apply {
            restoreDnsFailure = RpcException(ErrorCode.TIMEOUT, "dns restore timed out")
        }

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.installationConfirmed)
        val failure = result.failures.single().error
        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertTrue(failure.message.startsWith("restore the main Private DNS: dns restore timed out"))
        assertFalse("restore-mdmservice" in steps.events)
        assertTrue("restart-ensure" in steps.events)
        assertFalse("clear-journal" in steps.events)
        assertTrue(steps.journal != null)
    }

    @Test
    fun aCaptureFailureDoesNotForceOfflineAndStillRestartsTheEnsure() {
        val steps = FakeSteps().apply {
            captureFailure = RpcException(ErrorCode.UNAVAILABLE, "settings unavailable")
        }

        val result = CompanionSetupFlow(steps).run()

        assertEquals(ErrorCode.UNAVAILABLE, result.failures.single().error.code)
        assertEquals(
            listOf("stop-ensure", "check-policy", "read-journal", "capture", "restart-ensure"),
            steps.events,
        )
        assertTrue(steps.journal == null)
        assertFalse("write-journal" in steps.events)
    }

    @Test
    fun recoversThePreviousJournalBeforeCapturingANewState() {
        val steps = FakeSteps(initialJournal = PREVIOUS_JOURNAL)

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.isEmpty())
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "check-recovery",
                "restore-dns",
                "restore-mdmservice",
                "clear-journal",
                "capture",
                "write-journal",
                "offline-dns",
                "kill-mdmservice",
                "await-mdmservice",
                "row",
                "install",
                "post-install-ensure",
                "verify-row",
                "restore-dns",
                "restore-mdmservice",
                "clear-journal",
                "restart-ensure",
            ),
            steps.events,
        )
        assertEquals(
            listOf(PREVIOUS_STATE.privateDns, STATE.privateDns),
            steps.restoredDns,
        )
        assertEquals(
            listOf(PREVIOUS_STATE.mdmserviceUid, STATE.mdmserviceUid),
            steps.restoredMdmservice,
        )
        assertEquals(listOf(STATE), steps.journalWrites)
        assertTrue(steps.journal == null)
    }

    @Test
    fun cleanupSettlesAnInterruptedSetupWithoutStartingAnotherSetup() {
        val steps = FakeSteps(initialJournal = PREVIOUS_JOURNAL).apply {
            restoreMdmserviceFailure = RpcException(ErrorCode.TIMEOUT, "service restore timed out")
        }

        val failed = runCatching { recoverCompanionSetupJournal(steps) }.exceptionOrNull() as RpcException

        assertEquals(ErrorCode.TIMEOUT, failed.code)
        assertEquals(PREVIOUS_JOURNAL, steps.journal)
        assertEquals(listOf("read-journal", "check-recovery", "restore-dns", "restore-mdmservice"), steps.events)

        steps.events.clear()
        steps.restoreMdmserviceFailure = null
        recoverCompanionSetupJournal(steps)

        assertEquals(
            listOf("read-journal", "check-recovery", "restore-dns", "restore-mdmservice", "clear-journal"),
            steps.events,
        )
        assertTrue(steps.journal == null)
    }

    @Test
    fun anUnsupportedOrMalformedJournalBlocksSetupAndRemainsStored() {
        val versionOne = """
            tekit.companion.setup.journal/1
            private_dns_mode=hostname
            private_dns_specifier=dns.example.test
            always_on_vpn_app=com.example.vpn
            always_on_vpn_lockdown=1
            confirm_dialog_state=0
            mdmservice_uid=10050
            mdmservice_app_op_mode=0
        """.trimIndent()
        val malformedVersionTwo = """
            tekit.companion.setup.journal/2
            private_dns_mode=hostname
            private_dns_specifier=dns.example.test
            mdmservice_uid=010050
        """.trimIndent()
        val invalidJournals = listOf(
            versionOne to "unsupported setup journal header",
            malformedVersionTwo to "mdmservice_uid is not canonically encoded",
        )

        for ((journal, expectedMessage) in invalidJournals) {
            val steps = FakeSteps(initialJournal = journal)

            val result = CompanionSetupFlow(steps).run()

            val failure = result.failures.single().error
            assertEquals(ErrorCode.INTERNAL, failure.code)
            assertTrue(failure.message, failure.message.contains(expectedMessage))
            assertEquals(
                listOf("stop-ensure", "check-policy", "read-journal", "restart-ensure"),
                steps.events,
            )
            assertEquals(journal, steps.journal)
        }
    }

    @Test
    fun aFailedPreviousJournalRecoveryStopsBeforeACaptureAndKeepsTheJournal() {
        val steps = FakeSteps(initialJournal = PREVIOUS_JOURNAL).apply {
            restoreDnsFailure = RpcException(ErrorCode.TIMEOUT, "dns restore timed out")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertEquals(
            "recover the previous setup journal: restore the main Private DNS of the previous setup: dns restore timed out",
            failure.message,
        )
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "check-recovery",
                "restore-dns",
                "restart-ensure",
            ),
            steps.events,
        )
        assertFalse("capture" in steps.events)
        assertFalse("write-journal" in steps.events)
        assertFalse("offline-dns" in steps.events)
        assertTrue(steps.journalWrites.isEmpty())
        assertEquals(PREVIOUS_JOURNAL, steps.journal)
    }

    @Test
    fun aRecoverySafetyConflictKeepsTheJournalAndSkipsRecoveryWrites() {
        val steps = FakeSteps(initialJournal = PREVIOUS_JOURNAL).apply {
            recoverySafetyFailure = RpcException(ErrorCode.UNAVAILABLE, "the main mdmservice UID has changed")
        }

        val result = CompanionSetupFlow(steps).run()

        assertEquals(ErrorCode.UNAVAILABLE, result.failures.single().error.code)
        assertEquals(
            listOf("stop-ensure", "check-policy", "read-journal", "check-recovery", "restart-ensure"),
            steps.events,
        )
        assertEquals(PREVIOUS_JOURNAL, steps.journal)
    }

    @Test
    fun aFailedPreviousJournalClearStopsBeforeACaptureAndKeepsTheJournal() {
        val steps = FakeSteps(initialJournal = PREVIOUS_JOURNAL).apply {
            clearJournalFailure = RpcException(ErrorCode.INTERNAL, "journal clear failed")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(
            "recover the previous setup journal: clear the previous setup journal: journal clear failed",
            failure.message,
        )
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "check-recovery",
                "restore-dns",
                "restore-mdmservice",
                "clear-journal",
                "restart-ensure",
            ),
            steps.events,
        )
        assertFalse("capture" in steps.events)
        assertFalse("write-journal" in steps.events)
        assertFalse("offline-dns" in steps.events)
        assertTrue(steps.journalWrites.isEmpty())
        assertEquals(PREVIOUS_JOURNAL, steps.journal)
    }

    @Test
    fun aJournalWriteFailureStopsBeforeTheDnsWrite() {
        val steps = FakeSteps().apply {
            writeJournalFailure = RpcException(ErrorCode.INTERNAL, "journal write failed")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals("write the setup journal: journal write failed", failure.message)
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "capture",
                "write-journal",
                "restart-ensure",
            ),
            steps.events,
        )
        assertFalse("offline-dns" in steps.events)
        assertFalse("kill-mdmservice" in steps.events)
        assertFalse("clear-journal" in steps.events)
        assertTrue(steps.journal == null)
    }

    @Test
    fun aJournalClearFailureIsReportedAndKeepsTheJournal() {
        val steps = FakeSteps().apply {
            clearJournalFailure = RpcException(ErrorCode.INTERNAL, "journal clear failed")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals("clear the setup journal: journal clear failed", failure.message)
        assertTrue("restore-dns" in steps.events)
        assertTrue("restore-mdmservice" in steps.events)
        assertTrue(
            steps.events.indexOf("clear-journal") < steps.events.indexOf("restart-ensure"),
        )
        assertTrue(steps.journal != null)
    }

    @Test
    fun theMethodIsPrimaryOnlyAndExclusive() {
        assertTrue(MutatingMethods.requiresExclusive(Methods.CompanionSetup.name))
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, Methods.CompanionSetup.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, Methods.CompanionSetup.name))
    }

    @Test
    fun theReportKeepsEachFailureWithOnlyItsError() {
        val report = CompanionSetupReport()
        assertTrue(report.succeeded)

        report.record(
            "write the setup journal",
            RpcException(ErrorCode.PERMISSION_DENIED, "the settings write was denied"),
        )
        report.record("verify the self row", IllegalStateException("cursor is closed"))

        assertFalse(report.succeeded)
        val failures = report.failures
        assertEquals(2, failures.size)
        assertEquals(ErrorCode.PERMISSION_DENIED, failures[0].error.code)
        assertEquals(
            "write the setup journal: the settings write was denied",
            failures[0].error.message,
        )
        assertEquals(ErrorCode.INTERNAL, failures[1].error.code)
        assertTrue(failures[1].error.message.contains("could not verify the self row"))
        assertTrue(failures[1].error.message.contains("cursor is closed"))
    }

    @Test
    fun theWireResultKeepsInstallationConfirmationAlongsideFailures() {
        val failures = listOf(
            CompanionSetupFailure(
                RpcError(ErrorCode.TIMEOUT, "restore the main Private DNS: timed out"),
            ),
        )

        for (installationConfirmed in listOf(false, true)) {
            val result = CompanionSetupResult(failures, installationConfirmed)
            val json = WireJson.json.encodeToString(CompanionSetupResult.serializer(), result)

            assertEquals(
                """{"failures":[{"error":{"code":"timeout","message":"restore the main Private DNS: timed out"}}],""" +
                    """"installationConfirmed":$installationConfirmed}""",
                json,
            )
            assertEquals(
                result,
                WireJson.json.decodeFromString(CompanionSetupResult.serializer(), json),
            )
        }
    }

    private class FakeSteps(
        initialInstalled: Boolean = false,
        private val recordedPolicy: Boolean = true,
        initialJournal: String? = null,
    ) : CompanionSetupSteps {
        val events = mutableListOf<String>()
        val restoredDns = mutableListOf<PrivateDnsState>()
        val restoredMdmservice = mutableListOf<Int?>()
        val journalWrites = mutableListOf<CompanionSetupState>()
        var journal: String? = initialJournal
        private var installed = initialInstalled
        var packageLookups = 0
            private set
        var recoverySafetyFailure: Exception? = null
        var captureFailure: Exception? = null
        var rowFailure: Exception? = null
        var registrationFailure: Exception? = null
        var installFailure: Exception? = null
        var refreshAfterInstallFailure: Exception? = null
        var postInstallEnsureFailure: Exception? = null
        var verifyRowFailure: Exception? = null
        var losePackageDuringVerification = false
        var restoreDnsFailure: Exception? = null
        var restoreMdmserviceFailure: Exception? = null
        var restartEnsureFailure: Exception? = null
        var writeJournalFailure: Exception? = null
        var clearJournalFailure: Exception? = null

        override fun stopEnsure() {
            events += "stop-ensure"
        }

        override fun hasRecordedPolicy(): Boolean {
            events += "check-policy"
            return recordedPolicy
        }

        override fun readPreviousJournal(): String? {
            events += "read-journal"
            return journal
        }

        override fun checkRecoverySafety(state: CompanionSetupState) {
            events += "check-recovery"
            recoverySafetyFailure?.let { throw it }
        }

        override fun clearJournal() {
            events += "clear-journal"
            clearJournalFailure?.let { throw it }
            journal = null
        }

        override fun writeJournal(state: CompanionSetupState) {
            events += "write-journal"
            writeJournalFailure?.let { throw it }
            check(journal == null) { "a surviving setup journal was overwritten" }
            journal = CompanionSetupJournalCodec.encode(state)
            journalWrites += state
        }

        override fun captureState(): CompanionSetupState {
            events += "capture"
            captureFailure?.let { throw it }
            return CompanionSetupFlowTest.STATE
        }

        override fun forceOfflineDns() {
            events += "offline-dns"
        }

        override fun killMdmservice() {
            events += "kill-mdmservice"
        }

        override fun awaitMdmserviceRestart() {
            events += "await-mdmservice"
        }

        override fun writeSelfRow() {
            events += "row"
            rowFailure?.let { throw it }
        }

        override fun mainCompanionInstalled(): Boolean {
            packageLookups += 1
            return installed
        }

        override fun ensureExistingInstallRegistration() {
            events += "register-existing"
            registrationFailure?.let { throw it }
        }

        override fun installMainCompanion() {
            events += "install"
            installFailure?.let { throw it }
            installed = true
            refreshAfterInstallFailure?.let { throw it }
        }

        override fun applyPostInstallEnsure() {
            events += "post-install-ensure"
            postInstallEnsureFailure?.let { throw it }
        }

        override fun verifySelfRow() {
            events += "verify-row"
            verifyRowFailure?.let { throw it }
            if (losePackageDuringVerification) {
                installed = false
                throw RpcException(ErrorCode.INTERNAL, "the main Companion is not installed")
            }
        }

        override fun restorePrivateDns(state: PrivateDnsState) {
            events += "restore-dns"
            restoredDns += state
            restoreDnsFailure?.let { throw it }
        }

        override fun restoreMdmservice(uid: Int?) {
            events += "restore-mdmservice"
            restoredMdmservice += uid
            restoreMdmserviceFailure?.let { throw it }
        }

        override fun restartEnsureIfInstalled() {
            events += "restart-ensure"
            restartEnsureFailure?.let { throw it }
        }
    }

    private companion object {
        val STATE = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "hostname", specifier = "dns.example.test"),
            mdmserviceUid = 10_050,
        )
        val PREVIOUS_STATE = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "off", specifier = null),
            mdmserviceUid = 20_100,
        )
        val PREVIOUS_JOURNAL = CompanionSetupJournalCodec.encode(PREVIOUS_STATE)
    }
}
