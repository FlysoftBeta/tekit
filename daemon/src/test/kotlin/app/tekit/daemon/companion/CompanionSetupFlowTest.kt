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
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "capture",
                "write-journal",
                "protect",
                "offline-dns",
                "kill-mdmservice",
                "await-mdmservice",
                "row",
                "install",
                "post-install-ensure",
                "verify-row",
                "restore-dns",
                "restore-vpn-settings",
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
    fun aPostInstallEnsureFailureStillRestoresDnsAndRestartsTheEnsure() {
        val steps = FakeSteps().apply {
            postInstallEnsureFailure = RpcException(ErrorCode.INTERNAL, "ensure pass failed")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertTrue(failure.message.startsWith("apply the main ensure policy: ensure pass failed"))
        assertTrue("row" in steps.events)
        assertTrue("install" in steps.events)
        assertFalse("verify-row" in steps.events)
        assertTrue("restore-dns" in steps.events)
        assertTrue("restore-vpn-settings" in steps.events)
        assertTrue("restore-mdmservice" in steps.events)
        assertTrue("restart-ensure" in steps.events)
        // The post-install protection was not verified, so the captured VPN settings are restored.
        assertEquals(listOf(false), steps.vpnRestoreKeep)
    }

    @Test
    fun aMissingPolicyFailsBeforeAnyDeviceWriteOrJournalRecovery() {
        val steps = FakeSteps(recordedPolicy = false, initialJournal = PREVIOUS_STATE)

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        assertTrue(
            failure.message.startsWith(
                "check the main policy is recorded: no Primary policy is recorded",
            ),
        )
        assertEquals(listOf("stop-ensure", "check-policy", "restart-ensure"), steps.events)
        assertTrue(steps.vpnRestoreKeep.isEmpty())
        assertFalse("read-journal" in steps.events)
        assertEquals(PREVIOUS_STATE, steps.journal)
    }

    @Test
    fun verifiedPostInstallVpnProtectionIsKeptByCleanup() {
        val steps = FakeSteps()

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.isEmpty())
        assertEquals(listOf(true), steps.vpnRestoreKeep)
    }

    @Test
    fun aPostInstallVerificationFailureRestoresTheCapturedVpnSettings() {
        val steps = FakeSteps().apply {
            postInstallEnsureFailure = RpcException(
                ErrorCode.INTERNAL,
                "the post-install state is not verified: the accessibility service is not enabled",
            )
        }

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.single().error.message.contains("not verified"))
        assertEquals(listOf(false), steps.vpnRestoreKeep)
        assertFalse("verify-row" in steps.events)
        assertTrue("restart-ensure" in steps.events)
    }

    @Test
    fun aDisabledVpnPolicyRestoresTheCapturedVpnSettings() {
        val steps = FakeSteps().apply { postInstallVpnVerified = false }

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.isEmpty())
        assertEquals(listOf(false), steps.vpnRestoreKeep)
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
        assertEquals(listOf(true, true), steps.vpnRestoreKeep)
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
    fun aDnsRestoreFailureStillRunsTheRemainingCleanupAndKeepsTheJournal() {
        val steps = FakeSteps().apply {
            restoreDnsFailure = RpcException(ErrorCode.TIMEOUT, "dns restore timed out")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertTrue(failure.message.startsWith("restore the main Private DNS: dns restore timed out"))
        assertTrue("restore-vpn-settings" in steps.events)
        assertTrue("restore-mdmservice" in steps.events)
        assertTrue("restart-ensure" in steps.events)
        assertFalse("clear-journal" in steps.events)
        assertTrue(steps.journal != null)
    }

    @Test
    fun aProtectionFailureRestoresTheCapturedVpnSettingsAndRestartsTheEnsure() {
        val steps = FakeSteps().apply {
            protectFailure = RpcException(ErrorCode.PERMISSION_DENIED, "protect failed")
        }

        val result = CompanionSetupFlow(steps).run()

        assertEquals(ErrorCode.PERMISSION_DENIED, result.failures.single().error.code)
        assertTrue("restore-vpn-settings" in steps.events)
        assertTrue("restart-ensure" in steps.events)
        assertFalse("offline-dns" in steps.events)
        assertFalse("restore-dns" in steps.events)
        assertFalse("restore-mdmservice" in steps.events)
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
        val steps = FakeSteps(initialJournal = PREVIOUS_STATE)

        val result = CompanionSetupFlow(steps).run()

        assertTrue(result.failures.isEmpty())
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "restore-dns",
                "restore-vpn-settings",
                "restore-mdmservice",
                "clear-journal",
                "capture",
                "write-journal",
                "protect",
                "offline-dns",
                "kill-mdmservice",
                "await-mdmservice",
                "row",
                "install",
                "post-install-ensure",
                "verify-row",
                "restore-dns",
                "restore-vpn-settings",
                "restore-mdmservice",
                "clear-journal",
                "restart-ensure",
            ),
            steps.events,
        )
        assertEquals(listOf(false, true), steps.vpnRestoreKeep)
        assertEquals(
            listOf(PREVIOUS_STATE.privateDns, STATE.privateDns),
            steps.restoredDns,
        )
        assertEquals(
            listOf(PREVIOUS_STATE.vpn, STATE.vpn),
            steps.restoredVpn,
        )
        assertEquals(
            listOf(PREVIOUS_STATE.vpn, STATE.vpn),
            steps.restoredMdmservice,
        )
        assertEquals(listOf(STATE), steps.journalWrites)
        assertTrue(steps.journal == null)
    }

    @Test
    fun aFailedPreviousJournalRecoveryStopsBeforeACaptureAndKeepsTheJournal() {
        val steps = FakeSteps(initialJournal = PREVIOUS_STATE).apply {
            restoreDnsFailure = RpcException(ErrorCode.TIMEOUT, "dns restore timed out")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertEquals(
            "restore the main Private DNS of the previous setup: dns restore timed out",
            failure.message,
        )
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "restore-dns",
                "restore-vpn-settings",
                "restore-mdmservice",
                "restart-ensure",
            ),
            steps.events,
        )
        assertFalse("capture" in steps.events)
        assertFalse("write-journal" in steps.events)
        assertFalse("protect" in steps.events)
        assertFalse("offline-dns" in steps.events)
        assertEquals(listOf(false), steps.vpnRestoreKeep)
        assertEquals(listOf(PREVIOUS_STATE.vpn), steps.restoredVpn)
        assertTrue(steps.journalWrites.isEmpty())
        assertEquals(PREVIOUS_STATE, steps.journal)
    }

    @Test
    fun aFailedPreviousJournalClearStopsBeforeACaptureAndKeepsTheJournal() {
        val steps = FakeSteps(initialJournal = PREVIOUS_STATE).apply {
            clearJournalFailure = RpcException(ErrorCode.INTERNAL, "journal clear failed")
        }

        val result = CompanionSetupFlow(steps).run()

        val failure = result.failures.single().error
        assertEquals(
            "clear the previous setup journal: journal clear failed",
            failure.message,
        )
        assertEquals(
            listOf(
                "stop-ensure",
                "check-policy",
                "read-journal",
                "restore-dns",
                "restore-vpn-settings",
                "restore-mdmservice",
                "clear-journal",
                "restart-ensure",
            ),
            steps.events,
        )
        assertFalse("capture" in steps.events)
        assertFalse("write-journal" in steps.events)
        assertFalse("protect" in steps.events)
        assertFalse("offline-dns" in steps.events)
        assertTrue(steps.journalWrites.isEmpty())
        assertEquals(PREVIOUS_STATE, steps.journal)
    }

    @Test
    fun aJournalWriteFailureStopsBeforeAnyProtectionOrDnsWrite() {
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
        assertFalse("protect" in steps.events)
        assertFalse("offline-dns" in steps.events)
        assertFalse("kill-mdmservice" in steps.events)
        assertFalse("restore-vpn-settings" in steps.events)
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
        assertTrue("restore-vpn-settings" in steps.events)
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
            "apply the pre-install VPN protection",
            RpcException(ErrorCode.PERMISSION_DENIED, "the app op was denied"),
        )
        report.record("verify the self row", IllegalStateException("cursor is closed"))

        assertFalse(report.succeeded)
        val failures = report.result().failures
        assertEquals(2, failures.size)
        assertEquals(ErrorCode.PERMISSION_DENIED, failures[0].error.code)
        assertEquals(
            "apply the pre-install VPN protection: the app op was denied",
            failures[0].error.message,
        )
        assertEquals(ErrorCode.INTERNAL, failures[1].error.code)
        assertTrue(failures[1].error.message.contains("could not verify the self row"))
        assertTrue(failures[1].error.message.contains("cursor is closed"))
    }

    @Test
    fun theResultCarriesFailuresOnly() {
        val result = CompanionSetupResult(
            listOf(
                CompanionSetupFailure(
                    RpcError(ErrorCode.TIMEOUT, "restore the main Private DNS: timed out"),
                ),
            ),
        )

        val json = WireJson.json.encodeToString(CompanionSetupResult.serializer(), result)

        assertEquals(
            """{"failures":[{"error":{"code":"timeout","message":"restore the main Private DNS: timed out"}}]}""",
            json,
        )
        assertEquals(
            result,
            WireJson.json.decodeFromString(CompanionSetupResult.serializer(), json),
        )
    }

    private class FakeSteps(
        initialInstalled: Boolean = false,
        private val recordedPolicy: Boolean = true,
        initialJournal: CompanionSetupState? = null,
    ) : CompanionSetupSteps {
        val events = mutableListOf<String>()
        val vpnRestoreKeep = mutableListOf<Boolean>()
        val restoredDns = mutableListOf<PrivateDnsState>()
        val restoredVpn = mutableListOf<VpnSetupState>()
        val restoredMdmservice = mutableListOf<VpnSetupState>()
        val journalWrites = mutableListOf<CompanionSetupState>()
        var journal: CompanionSetupState? = initialJournal
        private var installed = initialInstalled
        var captureFailure: Exception? = null
        var protectFailure: Exception? = null
        var rowFailure: Exception? = null
        var installFailure: Exception? = null
        var postInstallEnsureFailure: Exception? = null
        var postInstallVpnVerified: Boolean = true
        var verifyRowFailure: Exception? = null
        var restoreDnsFailure: Exception? = null
        var restoreVpnFailure: Exception? = null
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

        override fun readPreviousJournal(): CompanionSetupState? {
            events += "read-journal"
            return journal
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
            journal = state
            journalWrites += state
        }

        override fun captureState(): CompanionSetupState {
            events += "capture"
            captureFailure?.let { throw it }
            return CompanionSetupFlowTest.STATE
        }

        override fun protectVpn() {
            events += "protect"
            protectFailure?.let { throw it }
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

        override fun mainCompanionInstalled(): Boolean = installed

        override fun ensureExistingInstallRegistration() {
            events += "register-existing"
        }

        override fun installMainCompanion() {
            events += "install"
            installFailure?.let { throw it }
            installed = true
        }

        override fun applyPostInstallEnsure(): Boolean {
            events += "post-install-ensure"
            postInstallEnsureFailure?.let { throw it }
            return postInstallVpnVerified
        }

        override fun verifySelfRow() {
            events += "verify-row"
            verifyRowFailure?.let { throw it }
        }

        override fun restorePrivateDns(state: PrivateDnsState) {
            events += "restore-dns"
            restoredDns += state
            restoreDnsFailure?.let { throw it }
        }

        override fun restoreVpnSettings(state: VpnSetupState, keepVpnProtection: Boolean) {
            events += "restore-vpn-settings"
            vpnRestoreKeep += keepVpnProtection
            restoredVpn += state
            restoreVpnFailure?.let { throw it }
        }

        override fun restoreMdmservice(state: VpnSetupState) {
            events += "restore-mdmservice"
            restoredMdmservice += state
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
            vpn = VpnSetupState(
                alwaysOnApp = "com.example.vpn",
                alwaysOnLockdown = "1",
                confirmDialogState = 0,
                mdmserviceUid = 10_050,
                mdmserviceAppOpMode = 0,
            ),
        )
        val PREVIOUS_STATE = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "off", specifier = null),
            vpn = VpnSetupState(
                alwaysOnApp = "com.example.previous",
                alwaysOnLockdown = null,
                confirmDialogState = 1,
                mdmserviceUid = 20_100,
                mdmserviceAppOpMode = 1,
            ),
        )
    }
}
