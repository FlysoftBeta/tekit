package app.tekit.daemon

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import app.tekit.daemon.companion.CompanionSetupFlow
import app.tekit.daemon.companion.CompanionSetupJournalCodec
import app.tekit.daemon.companion.CompanionSetupState
import app.tekit.daemon.companion.CompanionSetupSteps
import app.tekit.daemon.companion.PrivateDnsState
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException

/** Runs setup with real package operations and an in-memory journal. */
internal class CompanionInstallSmoke(
    private val binding: PrimaryBinding,
    private val policyRecorded: Boolean,
    private val companionSession: () -> AppSession?,
) : CompanionSetupSteps {
    private val primary = binding.session
    private var journal: String? = null

    fun verify(): CompanionSetupResult {
        val result = CompanionSetupFlow(this).run()
        val expectedFailure = CompanionSetupFailure(
            RpcError(ErrorCode.INTERNAL, "apply the main ensure policy: $MISSING_ATTACHMENT"),
        )
        check(result.installationConfirmed && result.failures == listOf(expectedFailure)) {
            "Expected a confirmed Main User installation with a missing Companion attachment, got $result"
        }
        return result
    }

    override fun stopEnsure() = Unit
    override fun hasRecordedPolicy() = policyRecorded
    override fun readPreviousJournal() = journal
    override fun checkRecoverySafety(state: CompanionSetupState) = Unit

    override fun clearJournal() {
        journal = null
    }

    override fun captureState() = CompanionSetupState(PrivateDnsState(null, null), null)

    override fun writeJournal(state: CompanionSetupState) {
        journal = CompanionSetupJournalCodec.encode(state)
    }

    override fun forceOfflineDns() = Unit
    override fun killMdmservice() = Unit
    override fun awaitMdmserviceRestart() = Unit
    override fun writeSelfRow() = Unit
    override fun mainCompanionInstalled() = binding.mainPackages.isInstalledForUser(Endpoints.APP_PACKAGE)

    override fun ensureExistingInstallRegistration() {
        error("${Endpoints.APP_PACKAGE} is already installed for Main User")
    }

    override fun installMainCompanion() {
        val installedPrimary = binding.packages.getPackageInfo(Endpoints.APP_PACKAGE)
        verifyPackage(installedPrimary, primary.appUid)
        val status = primary.packageManager.installExistingPackageAsUser(
            Endpoints.APP_PACKAGE, Endpoints.USER_ID, 0, PackageManager.INSTALL_REASON_USER,
        )
        check(status == INSTALL_SUCCEEDED) { "Android refused to install tekit for Main User (status $status)" }
    }

    override fun applyPostInstallEnsure() {
        val installedCompanion = binding.mainPackages.getPackageInfo(Endpoints.APP_PACKAGE)
        verifyPackage(installedCompanion, primary.appUid % Endpoints.USER_ID_RANGE)
        check(companionSession() == null) { "Companion attached before Main User test admin setup" }
        throw RpcException(ErrorCode.INTERNAL, MISSING_ATTACHMENT)
    }

    override fun verifySelfRow() = Unit
    override fun restorePrivateDns(state: PrivateDnsState) = Unit
    override fun restoreMdmservice(uid: Int?) = Unit
    override fun restartEnsureIfInstalled() = Unit

    private fun verifyPackage(info: PackageInfo, expectedUid: Int) {
        val app = checkNotNull(info.applicationInfo) { "No application info for ${Endpoints.APP_PACKAGE}" }
        check(
            info.packageName == Endpoints.APP_PACKAGE && app.uid == expectedUid &&
                info.longVersionCode == primary.versionCode.toLong() && info.versionName == primary.versionName &&
                app.sourceDir == primary.sourceDir && app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
        ) { "Android did not report Primary's Debug APK for uid $expectedUid" }
    }

    private companion object {
        const val INSTALL_SUCCEEDED = 1
        const val MISSING_ATTACHMENT = "the expected Main User Companion attachment is unavailable"
    }
}
