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

internal data class CompanionSetupState(
    val privateDns: PrivateDnsState,
    val mdmserviceUid: Int?,
)

internal data class CompanionSetupJournal(
    val state: CompanionSetupState,
    val vpnBeforeSetup: LegacySetupVpn? = null,
)

/** A read-only recovery guard for version 1 setup journals. */
internal data class LegacySetupVpn(val alwaysOnPackage: String?, val lockdown: Boolean) {
    fun canRestoreDns(currentPackage: String?, currentLockdown: Boolean): Boolean =
        (alwaysOnPackage.isNullOrEmpty() || alwaysOnPackage == currentPackage) &&
            (!lockdown || (!currentPackage.isNullOrEmpty() && currentLockdown))
}

/**
 * The side effects of one `companion.setup`, bound by the handler to the main-user settings,
 * package service, installer, ensure engine and MDM providers.
 */
internal interface CompanionSetupSteps {
    fun stopEnsure()

    /** Whether the Primary has recorded the policy the post-install ensure is to apply. */
    fun hasRecordedPolicy(): Boolean

    /**
     * Reads the operation journal captured by an interrupted setup, or returns null when no journal
     * is stored. A malformed journal is an error, not an absent journal.
     */
    fun readPreviousJournal(): CompanionSetupJournal?

    fun checkRecoverySafety(journal: CompanionSetupJournal)

    /** Clears the operation journal; the stored value must be gone after this returns. */
    fun clearJournal()

    fun captureState(): CompanionSetupState

    /**
     * Stores [state] as the operation journal before the forced DNS write.
     * A surviving journal is never overwritten.
     */
    fun writeJournal(state: CompanionSetupState)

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
     * post-install state back and fails when any required gate is missing.
     */
    fun applyPostInstallEnsure()

    fun verifySelfRow()

    fun restorePrivateDns(state: PrivateDnsState)

    /** Restarts the captured main-user mdmservice under the restored DNS. */
    fun restoreMdmservice(uid: Int?)

    fun restartEnsureIfInstalled()
}

/**
 * Journals the main user's Private DNS and mdmservice UID before the forced-offline window.
 * Setup verifies the installed Companion, applies its recorded device policy and verifies its MDM
 * row. Cleanup restores the DNS and process and clears the journal once recovery succeeds.
 */
internal class CompanionSetupFlow(private val steps: CompanionSetupSteps) {
    fun run(): CompanionSetupResult {
        val report = CompanionSetupReport()
        var state: CompanionSetupState? = null
        var journalWritten = false
        var dnsAttempted = false
        var mdmserviceAttempted = false
        var failed = false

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
            steps.checkRecoverySafety(previous)
            var recoveryFailed = false
            fun recover(what: String, block: () -> Unit) {
                if (!cleanup(what, block)) {
                    recoveryFailed = true
                }
            }

            recover("restore the main Private DNS of the previous setup") {
                steps.restorePrivateDns(previous.state.privateDns)
            }
            recover("restore mdmservice for the previous setup") {
                steps.restoreMdmservice(previous.state.mdmserviceUid)
            }
            if (!recoveryFailed) {
                recover("clear the previous setup journal") { steps.clearJournal() }
            }
            if (recoveryFailed) {
                failed = true
            }
        }
        stage("capture the main Private DNS and mdmservice UID") { state = steps.captureState() }
        stage("write the setup journal") {
            val captured = state
                ?: throw RpcException(ErrorCode.INTERNAL, "the setup state was not captured")
            steps.writeJournal(captured)
            journalWritten = true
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
            steps.applyPostInstallEnsure()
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
        restore("restore mdmservice") {
            if (captured != null && mdmserviceAttempted) steps.restoreMdmservice(captured.mdmserviceUid)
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
