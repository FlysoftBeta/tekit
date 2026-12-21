package app.tekit.primary.apps

import app.tekit.ipc.StreamedFile
import app.tekit.primary.PrimaryDaemonFixture
import app.tekit.primary.mdm.PrimaryCatalogue
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageVersions
import app.tekit.protocol.PackageVersionsParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodeParams
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.InstallClaim
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutsidePackageReadbackTest {
    @get:Rule val temp = TemporaryFolder()

    private val file get() = temp.root.resolve(AppStateStore.FILE_NAME)

    @Test
    fun previewReadsTheNamedPackageAndDistinguishesAbsenceFromMissingAndFailedReplies() = withSession { fixture ->
        val record = fixture.startRecord(AppStateStore(file))
        val apps = MainUserApps(record, fixture.session) {}
        val daemon = fixture.attachReady(1)
        val packageName = "example.app"
        val fullVersion = 0x1_0000_0007L

        coroutineScope {
            val installed = async { apps.observeOutsideInstall(packageName) }
            val call = daemon.next(Methods.PackageVersions)
            assertEquals(listOf(packageName), call.packageNames())
            call.success(
                Methods.PackageVersions,
                PackageVersions(mapOf(packageName to InstalledPackageVersion(fullVersion, "1.7"))),
            )
            assertEquals(OutsideInstallObservation.Installed(PackageVersion("1.7", fullVersion)), installed.await())

            val absent = async { apps.observeOutsideInstall(packageName) }
            daemon.next(Methods.PackageVersions)
                .success(Methods.PackageVersions, PackageVersions(mapOf(packageName to null)))
            assertEquals(OutsideInstallObservation.Absent, absent.await())

            val missing = async { apps.observeOutsideInstall(packageName) }
            daemon.next(Methods.PackageVersions)
                .success(Methods.PackageVersions, PackageVersions(mapOf("other.app" to null)))
            assertEquals(OutsideInstallObservation.Unknown, missing.await())

            val failed = async { apps.observeOutsideInstall(packageName) }
            daemon.next(Methods.PackageVersions).fail(ErrorCode.NOT_FOUND)
            assertEquals(OutsideInstallObservation.Unknown, failed.await())
        }
    }

    @Test
    fun registrationReadsTheNamedPackageAgainAfterConfirmationAndRejectsAMismatch() = withSession { fixture ->
        val store = AppStateStore(file)
        val saved = store.loadOrSeed(AppState())
        val record = fixture.startRecord(store)
        val catalogue = PrimaryCatalogue(record, fixture.session)
        val daemon = fixture.attachReady(1)
        val apk = apk("example.app")
        val prepared = PreparedInstall(
            apk, SplitPlan.NONE, StreamedFile(apk.size, apk.md5) { error("unexpected APK read") },
            emptyMap(), null, { error("unexpected icon read") }, null,
        )

        coroutineScope {
            val unknown = async { runCatching { catalogue.registerOutside(prepared, acceptUnknownVersion = false) } }
            val preflight = daemon.next(Methods.PackageVersions)
            assertEquals(listOf(apk.packageName), preflight.packageNames())
            preflight.fail(ErrorCode.INTERNAL)
            assertTrue(unknown.await().exceptionOrNull() is ConfirmUnknownOutsideVersion)
            assertEquals(saved, record.state)

            val mismatch = async { runCatching { catalogue.registerOutside(prepared, acceptUnknownVersion = true) } }
            daemon.next(Methods.PackageVersions).success(
                Methods.PackageVersions,
                PackageVersions(mapOf(apk.packageName to InstalledPackageVersion(0x1_0000_0007L, "higher"))),
            )
            assertTrue(mismatch.await().exceptionOrNull() is InstallPackageException)
            assertEquals(saved, record.state)

            val registration = async { catalogue.registerOutside(prepared, acceptUnknownVersion = false) }
            daemon.next(Methods.PackageVersions)
                .success(Methods.PackageVersions, PackageVersions(mapOf(apk.packageName to null)))
            daemon.next(Methods.MdmRowWrite).success(Methods.MdmRowWrite, Unit)
            registration.await()
            assertEquals(saved.copy(mdmScope = listOf(apk.packageName)), record.state)
        }
    }

    @Test
    fun refreshBatchesOnlyTrackedNamesMissingFromTheCatalogueAndSettlesExactClaims() = withSession { fixture ->
        val exact = InstallClaim("example.exact", 7, 1L)
        val mismatch = InstallClaim("example.exact", 8, 2L)
        val absent = InstallClaim("example.absent", 7, 1L)
        val omitted = InstallClaim("example.omitted", 7, 1L)
        val failed = InstallClaim("example.failed", 7, 1L)
        val visible = "example.visible"
        val covered = listOf(exact.packageName, absent.packageName, omitted.packageName)
        val firstBatch = covered + List(PackageVersionsParams.MAX_PACKAGES - covered.size) { "example.extra$it" }
        val store = AppStateStore(file)
        val saved = store.loadOrSeed(
            AppState(
                managedApps = listOf(visible, Endpoints.APP_PACKAGE),
                mdmScope = firstBatch + listOf(visible, failed.packageName),
                installClaims = listOf(exact, mismatch, absent, omitted, failed),
            ),
        )
        val record = fixture.startRecord(store)
        var vpnRefreshes = 0
        val apps = MainUserApps(record, fixture.session) { vpnRefreshes++ }
        val daemon = fixture.attachReady(1)
        val catalogue = MdmApps(listOf(MdmApp(apk(visible).toMdmRow())), truncated = true)

        coroutineScope {
            val refresh = async { apps.refreshCatalogue() }
            daemon.next(Methods.MdmApps).success(Methods.MdmApps, catalogue)
            val first = daemon.next(Methods.PackageVersions)
            assertEquals(firstBatch, first.packageNames())
            first.success(
                Methods.PackageVersions,
                PackageVersions(mapOf(
                    exact.packageName to InstalledPackageVersion(7L, "1.7"),
                    absent.packageName to null,
                    failed.packageName to InstalledPackageVersion(7L, "1.7"),
                )),
            )
            val second = daemon.next(Methods.PackageVersions)
            assertEquals(listOf(failed.packageName), second.packageNames())
            second.fail(ErrorCode.INTERNAL)

            val loaded = checkNotNull(refresh.await())
            assertEquals(catalogue, loaded.catalogue)
            val settled = saved.copy(
                managedApps = saved.managedApps + exact.packageName,
                installClaims = saved.installClaims - exact,
            )
            assertEquals(settled, record.state)
            assertEquals(settled, AppStateCodec.decode(file.readText()))
            assertEquals(1, vpnRefreshes)

            val rows = outsideAppsOf(loaded, record.state).associateBy { it.packageName }
            assertEquals(
                OutsideInstallObservation.Installed(PackageVersion("1.7", 7L)),
                rows.getValue(exact.packageName).installation,
            )
            assertNull(rows.getValue(exact.packageName).hasRegistration)
            assertTrue(rows.getValue(exact.packageName).installPending)
            assertEquals(OutsideInstallObservation.Absent, rows.getValue(absent.packageName).installation)
            assertEquals(OutsideInstallObservation.Unknown, rows.getValue(omitted.packageName).installation)
            assertEquals(OutsideInstallObservation.Unknown, rows.getValue(failed.packageName).installation)
            assertEquals(OutsideInstallObservation.Absent, rows.getValue(visible).installation)
            assertEquals(true, rows.getValue(visible).hasRegistration)
        }
    }

    @Test
    fun aCatalogueFailurePreservesTheErrorAndStillSettlesTrackedPackageVersions() = withSession { fixture ->
        val claim = InstallClaim("example.pending", 7, 1L)
        val store = AppStateStore(file)
        val saved = store.loadOrSeed(AppState(installClaims = listOf(claim)))
        val record = fixture.startRecord(store)
        val apps = MainUserApps(record, fixture.session) {}
        val daemon = fixture.attachReady(1)

        coroutineScope {
            val refresh = async { apps.refreshCatalogue() }
            daemon.next(Methods.MdmApps).fail(ErrorCode.UNAVAILABLE)
            val versions = daemon.next(Methods.PackageVersions)
            assertEquals(listOf(claim.packageName), versions.packageNames())
            versions.success(
                Methods.PackageVersions,
                PackageVersions(mapOf(claim.packageName to InstalledPackageVersion(7L, "1.7"))),
            )

            val loaded = checkNotNull(refresh.await())
            assertNull(loaded.catalogue)
            assertEquals(ErrorCode.UNAVAILABLE, (loaded.catalogueFailure as? RpcException)?.code)
            assertEquals(saved.copy(managedApps = listOf(claim.packageName), installClaims = emptyList()), record.state)
            val row = outsideAppsOf(loaded, record.state).single()
            assertNull(row.hasRegistration)
            assertEquals(OutsideInstallObservation.Installed(PackageVersion("1.7", 7L)), row.installation)
        }
    }

    @Test
    fun aSupplementalReplyFromTheReplacedSessionCannotSettleAClaim() = withSession { fixture ->
        val claim = InstallClaim("example.pending", 7, 1L)
        val store = AppStateStore(file)
        val saved = store.loadOrSeed(AppState(installClaims = listOf(claim)))
        val record = fixture.startRecord(store)
        val apps = MainUserApps(record, fixture.session) { error("unexpected claim settlement") }
        val daemon = fixture.attachReady(1)

        coroutineScope {
            val refresh = async { apps.refreshCatalogue() }
            daemon.next(Methods.MdmApps).success(Methods.MdmApps, MdmApps(emptyList()))
            val stale = daemon.next(Methods.PackageVersions)
            val replacement = fixture.attachReady(2)
            stale.success(
                Methods.PackageVersions,
                PackageVersions(mapOf(claim.packageName to InstalledPackageVersion(7L, "1.7"))),
            )

            assertNull(refresh.await())
            assertEquals(saved, record.state)
            assertTrue(replacement.calls.tryReceive().isFailure)
        }
    }

    private fun apk(name: String) = LocalApk(name, 7L, "1.7", "signature", "digest", 1L, name)

    private fun PrimaryDaemonFixture.Call.packageNames(): List<String> =
        Methods.PackageVersions.decodeParams(WireJson.json.parseToJsonElement(params)).packageNames

    private fun withSession(test: suspend (PrimaryDaemonFixture) -> Unit) = runBlocking {
        withTimeout(5_000) {
            val fixture = PrimaryDaemonFixture(this)
            try {
                test(fixture)
            } finally {
                fixture.observer.cancel()
            }
        }
    }
}
