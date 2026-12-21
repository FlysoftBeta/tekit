package app.tekit.primary.update

import android.app.Instrumentation
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.BuildConfig
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.currentUserId
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.primary.PrimaryRuntime
import app.tekit.primary.PrimaryState
import app.tekit.primary.apps.ApkStream
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodeParams
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.UpdatePhase
import app.tekit.state.UpdateState
import app.tekit.ui.updateSummary
import com.github.luben.zstd.ZstdOutputStream
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class PrimaryUpdateInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(150)

    @Test
    @Suppress("DEPRECATION")
    fun primaryUpdateRecoversAfterReplacement() {
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString("primaryUpdate")
        assumeTrue(mode != null)
        require(mode in setOf("stage", "verify", "real-stage", "real-verify")) { "Invalid primaryUpdate mode $mode" }
        val staging = mode == "stage" || mode == "real-stage"
        val profileUser = requireNotNull(arguments.getString("managedProfileUser")?.toIntOrNull()) {
            "Primary update smoke requires an integer managedProfileUser argument"
        }
        require(profileUser > 0) { "managedProfileUser must name a Managed Profile" }
        val expectedSha256 = requireNotNull(arguments.getString("updateSha256")) { "Missing updateSha256" }
        require(Regex("[0-9a-f]{64}").matches(expectedSha256)) { "Invalid updateSha256" }
        val expectedProductVersion = requireNotNull(arguments.getString("updateProductVersion")) {
            "Missing updateProductVersion"
        }
        require(PRODUCT_VERSION.matches(expectedProductVersion) && expectedProductVersion != BASELINE_VERSION) {
            "Invalid candidate updateProductVersion $expectedProductVersion"
        }

        assertTrue(
            "Primary update smoke requires an Android 9 x86_64 emulator",
            Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"),
        )
        assertEquals("Instrumentation must run in the selected profile", profileUser, currentUserId())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TekitApplication
        assertTrue(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val policy = checkNotNull(app.getSystemService(DevicePolicyManager::class.java))
        val admin = ComponentName(app, PrimaryAdminReceiver::class.java)
        assertTrue(policy.isProfileOwnerApp(app.packageName))
        assertTrue(policy.isAdminActive(admin) && policy.isManagedProfile(admin))
        assertFalse(policy.isAffiliatedUser)
        assertEquals(RuntimeRole.PRIMARY, app.role)
        if (mode == "stage" || mode == "verify") {
            assertFalse("The simulated update requires no production Daemon attachment", DaemonRegistry.isConnected())
        }

        val installed = app.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
        assertEquals(VERSION_CODE.toLong(), installed.longVersionCode)
        assertEquals(VERSION_NAME, installed.versionName)
        val baseApk = File(checkNotNull(installed.applicationInfo).sourceDir)
        val installedVersion = if (staging) BASELINE_VERSION else expectedProductVersion
        // One test APK runs against both builds. Read the field without inlining its value.
        assertEquals(installedVersion, BuildConfig::class.java.getField("PRODUCT_VERSION").get(null))
        assertEquals(installedVersion, productVersion(baseApk))
        val installedBytes = baseApk.inputStream().use(::fingerprint)
        assertSavedPreferences(savedState(app))

        if (mode == "real-stage") {
            assertNotEquals(expectedSha256, installedBytes.sha256)
            stageRealUpdate(instrumentation, app, expectedSha256, expectedProductVersion)
            report(instrumentation, "real-dispatched")
            return
        }

        val result = if (staging) {
            assertNotEquals(expectedSha256, installedBytes.sha256)
            val signer = checkNotNull(installed.signingInfo?.apkContentsSigners).single()
            val signature = MessageDigest.getInstance("MD5").digest(signer.toByteArray()).toHex()
            stage(instrumentation, app, signature, installedBytes.md5, expectedSha256, expectedProductVersion)
            "staged"
        } else {
            assertEquals(expectedSha256, installedBytes.sha256)
            verify(app, installedBytes.md5, expectedProductVersion)
            if (mode == "real-verify") {
                val previousPid = checkNotNull(arguments.getString("previousDaemonPid")?.toIntOrNull())
                require(previousPid > 0) { "Missing baseline Daemon PID" }
                verifyDaemonReplacement(app, expectedProductVersion, previousPid)
                "real-verified"
            } else {
                "verified"
            }
        }
        val summary = updateSummary(app, app.primaryRuntime.snapshot)
        assertTrue("Maintenance must show target $expectedProductVersion in $summary", expectedProductVersion in summary)
        val expectedStatus = app.getString(if (staging) R.string.update_installing else R.string.update_complete)
        assertTrue("Maintenance must show $expectedStatus in $summary", expectedStatus in summary)
        report(instrumentation, result)
    }

    private fun stageRealUpdate(
        instrumentation: Instrumentation,
        app: TekitApplication,
        expectedSha256: String,
        expectedProductVersion: String,
    ) = runBlocking {
        val archive = File.createTempFile("primary-update-", ".tar.zst", app.cacheDir)
        try {
            val candidate = writeUpdateArchive(instrumentation, archive, expectedProductVersion)
            assertEquals(expectedSha256, candidate.sha256)
            assertEquals(UpdatePhase.IDLE, savedState(app).update.phase)
            val baseline = awaitReadyDaemon(app, BASELINE_VERSION)
            instrumentation.sendStatus(2, Bundle().apply {
                putString("tekitPrimaryUpdate", "real-dispatching")
                putInt("tekitPreviousDaemonPid", baseline.pid)
            })
            val result = app.primaryRuntime.selfUpdate.applyPackage(archive) {
                error("Unexpected update volume $it")
            }
            if (result is SelfUpdateCompletion.Failed && !result.unconfirmed) {
                throw AssertionError("The real update was rejected", result.failure)
            }
        } finally {
            archive.delete()
        }
    }

    private fun verifyDaemonReplacement(
        app: TekitApplication,
        expectedProductVersion: String,
        baselinePid: Int,
    ) = runBlocking {
        val successor = awaitReadyDaemon(app, expectedProductVersion)
        assertNotEquals("The candidate must attach to a new Daemon process", baselinePid, successor.pid)
        app.primaryRuntime.stopDaemon()
        withTimeout(30_000) { DaemonRegistry.attachments.first { it == null } }
        Unit
    }

    private suspend fun awaitReadyDaemon(app: TekitApplication, version: String): DaemonStatus =
        withTimeout(75_000) {
            val runtime = app.primaryRuntime
            val ready = runtime.snapshotFlow.first { snapshot ->
                snapshot.daemonStatus?.daemonVersion == version && runtime.daemonReady
            }
            checkNotNull(ready.daemonStatus).also { status ->
                assertEquals(Endpoints.SYSTEM_UID, status.uid)
                assertEquals(Process.myUid(), status.appUid)
                assertTrue(status.appConnected)
                assertTrue(status.pid > 0)
            }
        }

    private fun report(instrumentation: Instrumentation, status: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitPrimaryUpdate", status) })
    }

    private fun stage(
        instrumentation: Instrumentation,
        app: TekitApplication,
        signature: String,
        installedMd5: String,
        expectedSha256: String,
        expectedProductVersion: String,
    ) = runBlocking {
        val archive = File.createTempFile("primary-update-", ".tar.zst", app.cacheDir)
        val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val candidate = writeUpdateArchive(instrumentation, archive, expectedProductVersion)
            assertEquals(expectedSha256, candidate.sha256)
            assertNotEquals(installedMd5, candidate.md5)

            // Use Primary's live record so this fixture shares its lock and publication path.
            val record = PrimaryRuntime::class.java.getDeclaredField("record").run {
                isAccessible = true
                get(app.primaryRuntime) as PrimaryState
            }
            assertNull(withTimeout(30_000) { record.awaitLoad() })
            assertEquals(UpdatePhase.IDLE, record.state.update.phase)
            val expectedRequest = UpdateInstallParams(
                packageName = Endpoints.APP_PACKAGE,
                versionCode = VERSION_CODE,
                versionName = VERSION_NAME,
                signature = signature,
                md5 = candidate.md5,
                size = candidate.size,
                timeoutMs = SelfUpdate.DEFAULT_TIMEOUT_MS,
            )
            var pendingAtDispatch: UpdateState? = null
            var dispatchCount = 0
            val service = object : IDaemonService.Default() {
                private val binder = Binder()

                override fun asBinder(): IBinder = binder

                override fun callWithFile(
                    method: String,
                    paramsJson: String,
                    file: ParcelFileDescriptor,
                    callback: IDaemonCallback,
                ) {
                    dispatchCount++
                    assertEquals(Methods.UpdateInstall.name, method)
                    val params = Methods.UpdateInstall.decodeParams(WireJson.json.parseToJsonElement(paramsJson))
                    assertEquals(expectedRequest, params)
                    val pending = savedState(app).update
                    assertTarget(pending, UpdatePhase.INSTALLING, candidate.md5, expectedProductVersion)
                    assertEquals(pending, record.state.update)
                    ParcelFileDescriptor.AutoCloseInputStream(file).use { input ->
                        assertEquals(candidate, fingerprint(input))
                        file.checkError()
                    }
                    pendingAtDispatch = pending
                    // The receiver consumed the APK before the reply was lost.
                    throw DeadObjectException()
                }
            }
            val attachment = DaemonRegistry.Attachment(service, 1L)
            val daemon = DaemonClient({ attachment }, { attachment })
            val update = SelfUpdate(app, record, updateScope, { daemon }, { error(it) })
            val result = update.applyPackage(archive) { error("Unexpected update volume $it") }
            check(result is SelfUpdateCompletion.Failed) { "Primary reported success despite the lost reply" }
            assertTrue(result.unconfirmed)
            assertEquals(ErrorCode.DISCONNECTED, (result.failure as RpcException).code)
            val pending = checkNotNull(pendingAtDispatch) { "The receiver never consumed the update" }
            val retry = update.applyPackage(archive) { error("Unexpected update volume $it") }
            check(retry is SelfUpdateCompletion.Failed) { "Primary accepted a second update while verification was pending" }
            assertFalse("Primary must reject the retry before dispatch", retry.unconfirmed)
            assertEquals("Primary must dispatch only the original update", 1, dispatchCount)
            assertEquals(pending, record.state.update)
            val saved = savedState(app)
            assertEquals(pending, saved.update)
            assertSavedPreferences(saved)
        } finally {
            updateScope.cancel()
            archive.delete()
        }
    }

    private fun verify(app: TekitApplication, installedMd5: String, expectedProductVersion: String) = runBlocking {
        val snapshot = withTimeout(30_000) {
            app.primaryRuntime.snapshotFlow.first { it.state.update.phase == UpdatePhase.COMPLETE }
        }
        assertTarget(snapshot.state.update, UpdatePhase.COMPLETE, installedMd5, expectedProductVersion)
        val saved = savedState(app)
        assertEquals(snapshot.state.update, saved.update)
        assertSavedPreferences(saved)
    }

    private fun assertTarget(update: UpdateState, phase: UpdatePhase, md5: String, productVersion: String) {
        assertEquals(phase, update.phase)
        assertEquals(productVersion, update.targetProductVersion)
        assertEquals(VERSION_CODE, update.targetVersionCode)
        assertEquals(md5, update.targetMd5)
        assertTrue(update.startedAt > 0L)
        assertNull(update.detail)
    }

    private fun assertSavedPreferences(saved: AppState) {
        assertFalse("Bootstrap must settle the installer configuration", saved.installerConfigPending)
        assertFalse("Primary must retain the saved automatic Activation preference", saved.config.autoActivation)
    }

    private fun savedState(app: TekitApplication): AppState {
        val storage = app.createDeviceProtectedStorageContext()
        return AppStateCodec.decodeCurrentRecord(File(storage.filesDir, AppStateStore.FILE_NAME).readBytes())
    }

    private fun productVersion(apk: File): String = ZipFile(apk).use { zip ->
        val entry = checkNotNull(zip.getEntry("assets/tekit-version.properties"))
        val properties = Properties().apply { zip.getInputStream(entry).use { load(it) } }
        checkNotNull(properties.getProperty("productVersion"))
    }

    private fun writeUpdateArchive(
        instrumentation: Instrumentation,
        archive: File,
        expectedProductVersion: String,
    ): Fingerprint {
        val automation = instrumentation.uiAutomation
        val stat = automation.executeShellCommand("stat -c %s $CANDIDATE_PATH")
        val apkSize = ParcelFileDescriptor.AutoCloseInputStream(stat).bufferedReader().use { reader ->
            checkNotNull(reader.readLine()?.toLongOrNull()) { "Could not read size of $CANDIDATE_PATH" }
        }
        assertTrue(apkSize in 1..UpdatePackage.MAX_APK_BYTES)

        val sha256 = MessageDigest.getInstance("SHA-256")
        val staged = archive.outputStream().use { output ->
            TarArchiveOutputStream(ZstdOutputStream(output)).use { tar ->
                tar.putArchiveEntry(TarArchiveEntry(UpdatePackage.APK_ENTRY).apply { size = apkSize })
                val source = automation.executeShellCommand("cat $CANDIDATE_PATH")
                val apk = ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                    ApkStream.read(DigestInputStream(input, sha256), sink = tar, readTekitVersion = true)
                }
                tar.closeArchiveEntry()
                apk
            }
        }
        assertEquals(expectedProductVersion, staged.productVersion)
        return Fingerprint(staged.size, sha256.digest().toHex(), staged.md5)
    }

    private fun fingerprint(input: InputStream): Fingerprint {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            size += count
            check(size <= UpdatePackage.MAX_APK_BYTES) { "The APK exceeds the self-update limit" }
            sha256.update(buffer, 0, count)
            md5.update(buffer, 0, count)
        }
        return Fingerprint(size, sha256.digest().toHex(), md5.digest().toHex())
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private data class Fingerprint(val size: Long, val sha256: String, val md5: String)

    private companion object {
        const val CANDIDATE_PATH = "/data/local/tmp/tekit-primary-update.apk"
        const val BASELINE_VERSION = "0.0.1"
        const val VERSION_CODE = 110
        const val VERSION_NAME = "tekit"
        val PRODUCT_VERSION = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
    }
}
