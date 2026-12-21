package app.tekit.primary.apps

import android.content.pm.PackageInstaller
import android.os.UserManager
import app.tekit.R
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.ipc.StreamedFile
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDomainsTest {
    @Test
    fun outsideInstallationUsesTheObservedVersion() {
        val fullVersion = 0x1_0000_000DL
        val observed = MdmApp(row("example"), installedVersionCode = fullVersion, installedVersionName = "1.3")
        val catalogue = MdmApps(listOf(observed), truncated = false)
        val state = AppState(mdmScope = listOf("example"))

        val app = outsideAppsOf(MainUserCatalogue(Result.success(catalogue)), state).single()
        assertEquals(
            OutsideInstallObservation.Installed(PackageVersion("1.3", fullVersion)),
            app.installation,
        )
        assertEquals(true, app.hasRegistration)
        assertEquals(false, app.trackedInstall)
        assertTrue(app.canUninstall)
        assertEquals(emptyList<SystemApp>(), systemAppsOf(catalogue, state))
    }

    @Test
    fun outsideMembershipDoesNotSupplyAnInstalledVersion() {
        val state = AppState(
            managedApps = listOf("installed", Endpoints.APP_PACKAGE),
            mdmScope = listOf("installed", ""),
            installClaims = listOf(InstallClaim("pending", 3, 1)),
        )
        val catalogue = MdmApps(emptyList(), truncated = false)
        val apps = outsideAppsOf(MainUserCatalogue(Result.success(catalogue)), state)
        assertEquals(listOf("installed", "pending"), apps.map(OutsideApp::packageName))
        apps.forEach { app ->
            assertEquals(true, app.trackedInstall)
            assertEquals(false, app.hasRegistration)
            assertEquals(OutsideInstallObservation.Unknown, app.installation)
        }
        assertFalse(apps[0].installPending)
        assertTrue(apps[1].installPending)
        assertNull(outsideAppsOf(null, state).first().hasRegistration)
        val truncated = MainUserCatalogue(Result.success(catalogue.copy(truncated = true)))
        assertNull(outsideAppsOf(truncated, state).first().hasRegistration)
    }

    @Test
    fun registrationRemainsVisibleAfterTheRemotePackageIsAbsent() {
        val observed = MdmApp(row("example"), installedVersionCode = null, installedVersionName = null)
        val state = AppState(mdmScope = listOf("example"))
        val app = outsideAppsOf(MainUserCatalogue(Result.success(MdmApps(listOf(observed)))), state).single()
        assertEquals(true, app.hasRegistration)
        assertEquals(OutsideInstallObservation.Absent, app.installation)
        assertFalse(app.canUninstall)
    }

    @Test
    fun installedVersionForAnOmittedRowDoesNotGrantUninstallForScopeAlone() {
        val packageName = "example"
        val readback = MainUserCatalogue(
            Result.success(MdmApps(emptyList(), truncated = true)),
            mapOf(packageName to InstalledPackageVersion(7L, "1.7")),
        )
        val state = AppState(mdmScope = listOf(packageName))
        val app = outsideAppsOf(readback, state).single()

        assertEquals(OutsideInstallObservation.Installed(PackageVersion("1.7", 7L)), app.installation)
        assertNull(app.hasRegistration)
        assertFalse(app.canUninstall)
        assertTrue(outsideAppsOf(readback, state.copy(managedApps = listOf(packageName))).single().canUninstall)
    }

    @Test
    fun profileInstallerDistinguishesSystemConfirmationAndFinalResults() {
        assertEquals(ProfileInstallOutcome.CONFIRM, profileInstallOutcome(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertEquals(ProfileInstallOutcome.SUCCESS, profileInstallOutcome(PackageInstaller.STATUS_SUCCESS))
        assertEquals(ProfileInstallOutcome.CANCELLED, profileInstallOutcome(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(ProfileInstallOutcome.BLOCKED, profileInstallOutcome(PackageInstaller.STATUS_FAILURE_BLOCKED))
        assertEquals(ProfileInstallOutcome.FAILED, profileInstallOutcome(PackageInstaller.STATUS_FAILURE_CONFLICT))
        assertEquals(ProfileInstallOutcome.FAILED, profileInstallOutcome(PackageInstaller.STATUS_FAILURE_TIMEOUT))
    }

    @Test
    fun missingAndUnknownProfileInstallStatusesLeaveTheResultUnconfirmed() {
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            profileInstallOutcome(Int.MIN_VALUE)
        }
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            profileInstallOutcome(99)
        }
    }

    @Test
    fun profileInstallRequiresTheObservedPackageAndFullVersion() {
        val longVersionCode = (1L shl 32) or 7L
        val apk = LocalApk("example", longVersionCode, "1.7", "signature", "digest", 1L, "Example")

        assertThrows(InstallPackageException::class.java) { apk.toMdmRow() }
        assertEquals(Int.MAX_VALUE, apk.copy(longVersionCode = Int.MAX_VALUE.toLong()).toMdmRow().versionCode)
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            apk.confirmProfileInstall { "another.package" to longVersionCode }
        }
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            apk.confirmProfileInstall { "example" to Int.MAX_VALUE.toLong() }
        }
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            apk.confirmProfileInstall { "example" to (longVersionCode + 1L) }
        }
        apk.confirmProfileInstall { "example" to longVersionCode }
    }

    @Test
    fun aProfilePackageReadFailureLeavesTheInstallUnconfirmed() {
        val apk = LocalApk("example", 7L, "1.7", "signature", "digest", 1L, "Example")
        val failure = IllegalStateException("package manager unavailable")

        val unconfirmed = assertThrows(ProfileInstallUnconfirmedException::class.java) {
            apk.confirmProfileInstall { throw failure }
        }

        assertSame(failure, unconfirmed.cause)
    }

    @Test
    fun cancellingTheProfilePackageReadPreservesCancellation() {
        val apk = LocalApk("example", 7L, "1.7", "signature", "digest", 1L, "Example")
        val cancelled = CancellationException("cancelled")

        val failure = assertThrows(CancellationException::class.java) {
            apk.confirmProfileInstall { throw cancelled }
        }

        assertSame(cancelled, failure)
    }

    @Test
    fun eitherProfilePolicyRestrictionTakesPrecedenceOverSourceAuthorization() {
        assertEquals(R.string.install_apps_restricted, profileInstallSourceFailure({ true }, { error("restricted") }))
        assertEquals(
            R.string.install_apps_restricted,
            profileInstallSourceFailure({ it == UserManager.DISALLOW_INSTALL_APPS }, { true }),
        )
        assertEquals(
            R.string.install_source_restricted,
            profileInstallSourceFailure({ it == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES }, { false }),
        )
        assertEquals(R.string.install_source_missing, profileInstallSourceFailure({ false }, { false }))
        assertNull(profileInstallSourceFailure({ false }, { true }))
    }

    @Test
    fun deviceWideInstallRestrictionIsNotARequestToRepeatBootstrap() {
        val global = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY
        assertEquals(
            R.string.install_source_restricted_globally,
            profileInstallSourceFailure({ it == global }, { error("source access cannot override policy") }, sdk = 29),
        )
        assertEquals(
            R.string.install_source_missing,
            profileInstallSourceFailure(
                hasRestriction = { key ->
                    check(key != global)
                    false
                },
                canRequest = { false },
                sdk = 28,
            ),
        )
    }

    @Test
    fun aFreshVersionObservationControlsRegistration() {
        val absent = OutsideInstallObservation.Absent
        val matching = OutsideInstallObservation.Installed(PackageVersion("1.7", 7L))
        val conflicting = OutsideInstallObservation.Installed(PackageVersion("1.6", 6L))
        val higher = OutsideInstallObservation.Installed(PackageVersion("higher", 0x1_0000_0007L))
        val unknown = OutsideInstallObservation.Unknown

        requireOutsideRegistrationVersion(absent, 7, acceptUnknownVersion = false)
        requireOutsideRegistrationVersion(matching, 7, acceptUnknownVersion = false)
        assertThrows(InstallPackageException::class.java) {
            requireOutsideRegistrationVersion(conflicting, 7, acceptUnknownVersion = true)
        }
        assertThrows(InstallPackageException::class.java) {
            requireOutsideRegistrationVersion(higher, 7, acceptUnknownVersion = false)
        }
        assertThrows(ConfirmUnknownOutsideVersion::class.java) {
            requireOutsideRegistrationVersion(unknown, 7, acceptUnknownVersion = false)
        }
        requireOutsideRegistrationVersion(unknown, 7, acceptUnknownVersion = true)
    }

    @Test
    fun packagesWithExpansionFilesAreUnavailableForOutsideRegistrationAndInstall() {
        val apk = LocalApk("example", 7, "1.7", "signature", "digest", 1L, "Example")
        val baseFile = StreamedFile(apk.size, apk.md5) { error("unopened APK") }
        val emptyObb = Expansions(File("example.xapk"), listOf("main.7.example.obb"), 0L)
        val packageWithObb = PreparedInstall(apk, SplitPlan.NONE, baseFile, emptyMap(), emptyObb, {
            error("unloaded icon")
        }, null)
        val packageWithoutObb = PreparedInstall(apk, SplitPlan.NONE, baseFile, emptyMap(), null, {
            error("unloaded icon")
        }, null)

        assertThrows(InstallPackageException::class.java) { packageWithObb.requireOutsideCompatible() }
        assertEquals(7, packageWithoutObb.requireOutsideCompatible())
    }

    @Test
    fun outsideInstallRejectsAnUnrepresentableVersionBeforeOpeningFiles() {
        val apk = LocalApk("example", 0x1_0000_0007L, "1.7", "signature", "digest", 1L, "Example")
        val baseFile = StreamedFile(apk.size, apk.md5) { error("unopened APK") }
        val prepared = PreparedInstall(apk, SplitPlan.NONE, baseFile, emptyMap(), null, {
            error("unloaded icon")
        }, null)
        assertThrows(InstallPackageException::class.java) { prepared.requireOutsideCompatible() }
    }

    @Test
    fun outsideInstallClaimsOnlySurviveAnUnconfirmedRequest() {
        val source = IOException("could not read APK")
        val timeout = RpcException(ErrorCode.TIMEOUT, "no reply")
        val noRequest = RpcException(ErrorCode.UNAVAILABLE, "pipe setup failed")

        assertFalse(InstallClaimPolicy.survives(noRequest))
        assertFalse(InstallClaimPolicy.survives(DaemonStreamWriteException(source, inputRejected = true, timeout)))
        assertFalse(InstallClaimPolicy.survives(DaemonStreamWriteException(source, inputRejected = false, noRequest)))
        assertTrue(InstallClaimPolicy.survives(DaemonStreamWriteException(source, inputRejected = false, timeout)))
        assertTrue(InstallClaimPolicy.survives(timeout))
    }

    @Test
    fun theCatalogueConfirmsOnlyTheObservedPackageAndInstalledVersion() {
        val observed = InstallClaim("example", 6, 1)
        val catalogueVersion = InstallClaim("example", 7, 2)
        val uninstalled = InstallClaim("absent", 7, 1)
        val unlisted = InstallClaim("unlisted", 6, 1)
        val higher = InstallClaim("higher", 7, 1)
        val catalogue = MdmApps(
            apps = listOf(
                MdmApp(row("example"), installedVersionCode = 6L),
                MdmApp(row("absent")),
                MdmApp(row("higher"), installedVersionCode = 0x1_0000_0007L),
            ),
            truncated = true,
        )

        val readback = MainUserCatalogue(Result.success(catalogue))
        val claims = listOf(observed, catalogueVersion, uninstalled, unlisted, higher)
        assertEquals(setOf(observed), readback.confirmedClaims(claims))
    }

    private fun row(packageName: String): app.tekit.protocol.MdmRow =
        LocalApk(packageName, 7, "1.7", "signature", "digest", 1L, packageName).toMdmRow()
}
