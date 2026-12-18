package app.tekit.daemon.companion

import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** The main Private DNS mode/specifier captured before the forced-offline window. */
internal data class PrivateDnsState(
    val mode: String?,
    val specifier: String?,
)

/**
 * The main-user VPN protection settings captured before the setup applies its one-shot measures.
 * [mdmserviceUid] is the main-user mdmservice UID and [mdmserviceAppOpMode] its `activate_vpn`
 * mode; both are null when mdmservice is not installed.
 */
internal data class VpnSetupState(
    val alwaysOnApp: String?,
    val alwaysOnLockdown: String?,
    val confirmDialogState: Int?,
    val mdmserviceUid: Int?,
    val mdmserviceAppOpMode: Int?,
)

/** Everything one `companion.setup` run captures for restoration. */
internal data class CompanionSetupState(
    val privateDns: PrivateDnsState,
    val vpn: VpnSetupState,
)

/**
 * The side effects of one `companion.setup`, bound by the handler to the main-user settings,
 * package service, installer, ensure engine and MDM providers.
 *
 * The main-user settings are captured before the pre-install protection changes them. The
 * protection and forced-offline operations are setup-only; the post-install ensure applies the
 * App's recorded policy while the forced-offline window is still active.
 */
internal interface CompanionSetupSteps {
    fun stopEnsure()

    /** Whether the Primary has recorded the policy the post-install ensure is to apply. */
    fun hasRecordedPolicy(): Boolean

    /**
     * Reads the operation journal captured by an interrupted setup, or returns null when no journal
     * is stored. A malformed journal is an error, not an absent journal.
     */
    fun readPreviousJournal(): CompanionSetupState?

    /** Clears the operation journal; the stored value must be gone after this returns. */
    fun clearJournal()

    fun captureState(): CompanionSetupState

    /**
     * Stores [state] as the operation journal before any pre-install protection or forced DNS write.
     * A surviving journal is never overwritten.
     */
    fun writeJournal(state: CompanionSetupState)

    fun protectVpn()

    fun forceOfflineDns()

    fun killMdmservice()

    fun awaitMdmserviceRestart()

    fun writeSelfRow()

    fun mainCompanionInstalled(): Boolean

    /** Ensures the whitelist and catalogue refresh through the install primitive for an existing install. */
    fun ensureExistingInstallRegistration()

    /** Installs the main Companion from the managed installed APK through the install primitive. */
    fun installMainCompanion()

    /**
     * Applies the recorded main policy and revives the loop, waits for the pass, then reads the
     * post-install state back and fails when any required gate is still missing. Returns whether the
     * post-install VPN protection was verified, so the cleanup may keep it.
     */
    fun applyPostInstallEnsure(): Boolean

    fun verifySelfRow()

    fun restorePrivateDns(state: PrivateDnsState)

    /**
     * Restores the captured VPN settings; [keepVpnProtection] skips the restore only when the
     * post-install VPN protection was verified in this run.
     */
    fun restoreVpnSettings(state: VpnSetupState, keepVpnProtection: Boolean)

    /** Restarts mdmservice under the restored DNS for the captured main-user UID in [state]. */
    fun restoreMdmservice(state: VpnSetupState)

    fun restartEnsureIfInstalled()
}

/**
 * Runs one callee-scheduled `companion.setup`:
 *
 * 1. stop the main ensure and require that the Primary has recorded its policy before any device
 *    write; a missing policy fails the run without modifying the device;
 * 2. recover a previous setup journal, if present: restore its Private DNS, VPN settings
 *    (`keepVpnProtection = false`) and mdmservice, then clear the journal only when every restore
 *    step succeeded; a failed recovery keeps the journal and stops before any new capture/write;
 * 3. capture Private DNS and VPN settings and write them to the operation journal before the first
 *    device write; a failed journal write stops before the protection/DNS writes;
 * 4. apply the one-shot pre-install VPN protection;
 * 5. force Private DNS to `127.0.0.1`, kill mdmservice by its exact UID and wait for its restart
 *    under that DNS;
 * 6. write the self row from the Managed Primary session and install/ensure the main Companion;
 * 7. apply and verify the recorded main ensure policy while the forced-offline window is active;
 * 8. restore Private DNS/mdmservice and the captured VPN settings unless the post-install VPN
 *    protection was verified, clear the journal only after those restore steps succeeded, then
 *    restart the main ensure when the main Companion is installed.
 *
 * The first failed main-user operation stops the sequence; the cleanup still runs in every case.
 * Completed side effects (row, install) are kept and no rollback is attempted. The result carries
 * failed operations only; internal stages are not exposed.
 */
internal class CompanionSetupFlow(private val steps: CompanionSetupSteps) {
    fun run(): CompanionSetupResult {
        val report = CompanionSetupReport()
        var state: CompanionSetupState? = null
        var journalWritten = false
        var protectAttempted = false
        var dnsAttempted = false
        var mdmserviceAttempted = false
        var failed = false
        var vpnProtectionVerified = false

        fun stage(what: String, block: () -> Unit) {
            if (failed) return
            try {
                block()
            } catch (failure: Exception) {
                report.record(what, failure)
                failed = true
            }
        }

        fun cleanup(what: String, block: () -> Unit): Boolean = try {
            block()
            true
        } catch (failure: Exception) {
            report.record(what, failure)
            false
        }

        stage("stop the main ensure") { steps.stopEnsure() }
        stage("check the main policy is recorded") {
            if (!steps.hasRecordedPolicy()) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "no Primary policy is recorded; system.policy must run before companion.setup",
                )
            }
        }
        stage("recover the previous setup journal") {
            val previous = steps.readPreviousJournal() ?: return@stage
            var recoveryFailed = false
            fun recover(what: String, block: () -> Unit) {
                if (!cleanup(what, block)) {
                    recoveryFailed = true
                }
            }

            recover("restore the main Private DNS of the previous setup") {
                steps.restorePrivateDns(previous.privateDns)
            }
            recover("restore the main VPN settings of the previous setup") {
                steps.restoreVpnSettings(previous.vpn, keepVpnProtection = false)
            }
            recover("restore mdmservice for the previous setup") {
                steps.restoreMdmservice(previous.vpn)
            }
            if (!recoveryFailed) {
                recover("clear the previous setup journal") { steps.clearJournal() }
            }
            if (recoveryFailed) {
                failed = true
            }
        }
        stage("capture the main Private DNS and VPN settings") { state = steps.captureState() }
        stage("write the setup journal") {
            val captured = state
                ?: throw RpcException(ErrorCode.INTERNAL, "the setup state was not captured")
            steps.writeJournal(captured)
            journalWritten = true
        }
        stage("apply the pre-install VPN protection") {
            protectAttempted = true
            steps.protectVpn()
        }
        stage("set the main Private DNS to ${FORCED_DNS}") {
            dnsAttempted = true
            steps.forceOfflineDns()
        }
        stage("kill mdmservice under the forced main Private DNS") {
            mdmserviceAttempted = true
            steps.killMdmservice()
        }
        stage("restart mdmservice under the forced main Private DNS") {
            steps.awaitMdmserviceRestart()
        }
        stage("write tekit's main-user MDM row") { steps.writeSelfRow() }
        stage("install or register the main Companion") {
            if (steps.mainCompanionInstalled()) {
                steps.ensureExistingInstallRegistration()
            } else {
                steps.installMainCompanion()
            }
        }
        stage("apply the main ensure policy") {
            if (!steps.mainCompanionInstalled()) {
                throw RpcException(ErrorCode.INTERNAL, "the main Companion is not installed after setup")
            }
            vpnProtectionVerified = steps.applyPostInstallEnsure()
        }
        stage("verify tekit's main-user MDM row") { steps.verifySelfRow() }

        val captured = state
        var restored = true
        fun restore(what: String, block: () -> Unit) {
            if (!cleanup(what, block)) {
                restored = false
            }
        }

        restore("restore the main Private DNS") {
            if (captured != null && dnsAttempted) steps.restorePrivateDns(captured.privateDns)
        }
        restore("restore the main VPN settings") {
            if (captured != null && protectAttempted) {
                steps.restoreVpnSettings(captured.vpn, vpnProtectionVerified)
            }
        }
        restore("restore mdmservice") {
            if (captured != null && mdmserviceAttempted) steps.restoreMdmservice(captured.vpn)
        }
        if (journalWritten && restored) {
            cleanup("clear the setup journal") { steps.clearJournal() }
        }
        cleanup("restart the main ensure") { steps.restartEnsureIfInstalled() }
        return report.result()
    }

    private companion object {
        const val FORCED_DNS = "127.0.0.1"
    }
}

/** The failures of one `companion.setup` run, in execution order. */
internal class CompanionSetupReport {
    private val entries = mutableListOf<CompanionSetupFailure>()

    val failures: List<CompanionSetupFailure>
        get() = entries.toList()

    val succeeded: Boolean
        get() = entries.isEmpty()

    fun result(): CompanionSetupResult = CompanionSetupResult(failures)

    fun record(what: String, failure: Exception) {
        entries += CompanionSetupFailure(companionSetupError(what, failure))
    }
}

/**
 * Converts one failed main-user operation into the wire error. An [RpcException] keeps its code and
 * message, prefixed with the operation; anything else becomes [ErrorCode.INTERNAL].
 */
internal fun companionSetupError(what: String, failure: Exception): RpcError {
    if (failure is RpcException) {
        val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
        return RpcError(failure.code, "$what: $detail")
    }
    return RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}")
}
