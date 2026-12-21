package app.tekit.primary.bootstrap

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.BuildConfig
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.primary.bootstrap.PrimaryStartupReceipt.Outcome.PREPARATION_FAILED
import app.tekit.primary.bootstrap.PrimaryStartupReceipt.Outcome.READY
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.toSharedPrimaryPreferences
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class UnreadablePrimaryInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun settingsKeepsUnreadableRecordAndWithholdsPreferences() {
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString(UnreadablePrimaryFixture.ARGUMENT)
        assumeTrue(mode != null)
        require(mode == "verify" || mode == "retry") { "Unknown unreadablePrimary verification mode: $mode" }
        val stageTransientRead = arguments.getString("stageTransientRead")
        require(stageTransientRead == null || (mode == "verify" && stageTransientRead == "true")) {
            "Staging a transient read failure requires unreadablePrimary=verify and stageTransientRead=true"
        }
        val profileUser = checkNotNull(arguments.getString("managedProfileUser")?.toIntOrNull()) {
            "Unreadable Primary smoke requires an integer managedProfileUser argument"
        }
        assertTrue("Expected a managedProfileUser greater than zero", profileUser > 0)
        assertEquals("Instrumentation must run in the requested profile", profileUser, currentUserId())
        assertTrue(
            "Unreadable Primary smoke requires an Android 9 x86_64 emulator",
            Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"),
        )

        val app = instrumentation.targetContext.applicationContext as TekitApplication
        assertTrue(
            "Unreadable Primary smoke requires a debug APK",
            app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
        )
        val policy = checkNotNull(app.getSystemService(DevicePolicyManager::class.java))
        val admin = ComponentName(app, PrimaryAdminReceiver::class.java)
        assertTrue("Tekit must own the test profile", policy.isProfileOwnerApp(app.packageName))
        assertTrue(
            "Primary must administer the test work profile",
            policy.isAdminActive(admin) && policy.isManagedProfile(admin),
        )
        assertFalse("The test requires an unaffiliated Profile Owner", policy.isAffiliatedUser)
        assertEquals("Tekit must run as Primary", RuntimeRole.PRIMARY, app.role)
        assertFalse("Unreadable Primary smoke requires no Daemon connection", DaemonRegistry.isConnected())

        val fixture = UnreadablePrimaryFixture(app)
        val saved = fixture.readBackup()
        val status = Bundle()
        if (mode == "verify") {
            verifyMalformedRecord(app, fixture, saved)
            status.putString(UnreadablePrimaryFixture.STATUS, "preserved")
            if (stageTransientRead == "true") {
                fixture.stageTransientRead(saved)
                status.putString(TRANSIENT_READ_STATUS, "staged")
            }
        } else {
            verifyTransientReadRecovery(app, fixture, saved)
            status.putString(TRANSIENT_READ_STATUS, "recovered")
            status.putString("tekitStartupReceipt", "replaced")
        }
        instrumentation.sendStatus(2, status)
    }

    private fun verifyMalformedRecord(app: TekitApplication, fixture: UnreadablePrimaryFixture, saved: ByteArray) {
        try {
            fixture.assertMalformedRecord()
            val mismatched = mismatchedVersionRequest()
            withSettings(app, mismatched) { settings ->
                assertTrue("A mismatched launch must finish without preparing Settings", settings.isFinishing)
                assertNull(readOutcome(mismatched))
            }
            val request = PrimaryStartupRequest.newToken(currentUserId(), BuildConfig.PRODUCT_VERSION)
            withSettings(app, request) {
                val error = settingsError(app, "无法解析 ${AppStateStore.FILE_NAME}")
                assertTrue("Settings must explain preservation", error.contains("原文件已保留"))
                assertFalse("Settings must omit the parser input", error.contains("tekitUnreadablePrimary"))
                assertUnready(app)
                assertEquals(PREPARATION_FAILED, readOutcome(request))
                fixture.assertMalformedRecord()
            }
        } finally {
            fixture.restore(saved)
        }
    }

    private fun verifyTransientReadRecovery(app: TekitApplication, fixture: UnreadablePrimaryFixture, saved: ByteArray) {
        val runtime = app.primaryRuntime
        val failedRequest = PrimaryStartupRequest.newToken(currentUserId(), BuildConfig.PRODUCT_VERSION)
        val readErrorPrefix = "读取或初始化 ${AppStateStore.FILE_NAME} 失败"
        try {
            fixture.assertTransientReadBlock()
            withSettings(app, failedRequest) {
                val error = settingsError(app, readErrorPrefix)
                assertTrue("Settings must report the read failure", error.contains("cannot read app state"))
                assertEquals("Primary must publish the read failure", error, runtime.lastError)
                assertUnready(app)
                assertEquals(PREPARATION_FAILED, readOutcome(failedRequest))
            }
        } finally {
            fixture.restoreTransientRead(saved)
        }

        val expected = AppStateCodec.decodeCurrentRecord(saved)
        val expectedPreferences = checkNotNull(expected.toSharedPrimaryPreferences())
        val readyRequest = PrimaryStartupRequest.newToken(currentUserId(), BuildConfig.PRODUCT_VERSION)
        withSettings(app, readyRequest) { settings ->
            awaitReceipt(readyRequest)
            assertNull("The new request must withdraw the preparation failure", readOutcome(failedRequest))
            assertTrue("Primary must publish the loaded record", runtime.configLoaded)
            assertEquals(expectedPreferences, runtime.sharedPrimaryPreferences)
            assertFalse("Primary must clear the load error", runtime.lastError.orEmpty().startsWith(readErrorPrefix))

            val mismatched = mismatchedVersionRequest()
            instrumentation.runOnMainSync {
                instrumentation.callActivityOnNewIntent(settings, startupIntent(app, mismatched))
            }
            assertEquals("A mismatched request must leave the ready receipt active", READY, readOutcome(readyRequest))
            assertNull(readOutcome(mismatched))

            val replacement = PrimaryStartupRequest.newToken(currentUserId(), BuildConfig.PRODUCT_VERSION)
            val legacy = "${replacement.substringBeforeLast(':')}:${BuildConfig.VERSION_CODE}"
            var superseded: PrimaryStartupReceipt.Outcome? = READY
            var retainedToken: String? = null
            instrumentation.runOnMainSync {
                instrumentation.callActivityOnNewIntent(settings, startupIntent(app, replacement))
                superseded = readOutcome(readyRequest)
                instrumentation.callActivityOnNewIntent(settings, startupIntent(app, legacy))
                retainedToken = settings.intent.getStringExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST)
            }
            assertNull("The new request must withdraw the previous receipt immediately", superseded)
            assertEquals("An invalid request must preserve the intent for window recreation", replacement, retainedToken)
            awaitReceipt(replacement)
            assertNull("The superseded request must stay withdrawn", readOutcome(readyRequest))
            assertNull(readOutcome(legacy))
            assertEquals(expectedPreferences, runtime.sharedPrimaryPreferences)
            fixture.assertRestoredRecord(saved)
        }
    }

    private fun awaitReceipt(request: String) {
        val deadline = SystemClock.elapsedRealtime() + SETTINGS_TIMEOUT_MS
        while (readOutcome(request) == null && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(100)
        }
        assertEquals("Settings must acknowledge the current request", READY, readOutcome(request))
    }

    private fun assertUnready(app: TekitApplication) {
        assertFalse("Primary must leave the product record unready", app.primaryRuntime.configLoaded)
        assertNull("An unready Primary must withhold shared preferences", app.primaryRuntime.sharedPrimaryPreferences)
    }

    private fun settingsError(app: TekitApplication, prefix: String): String {
        val device = UiDevice.getInstance(instrumentation)
        val selector = By.pkg(app.packageName).textStartsWith(prefix)
        return checkNotNull(device.wait(Until.findObject(selector), SETTINGS_TIMEOUT_MS)) {
            "Primary Settings did not show the preparation failure. Foreground package was ${device.currentPackageName}"
        }.text
    }

    private fun withSettings(app: TekitApplication, request: String, verify: (SettingsActivity) -> Unit) {
        val intent = startupIntent(app, request).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val settings = instrumentation.startActivitySync(intent) as SettingsActivity
        try {
            verify(settings)
        } finally {
            instrumentation.runOnMainSync { settings.finish() }
        }
    }

    private fun startupIntent(app: TekitApplication, request: String): Intent =
        Intent(app, SettingsActivity::class.java).putExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST, request)

    private fun mismatchedVersionRequest(): String {
        val otherVersion = if (BuildConfig.PRODUCT_VERSION == "0.0.0") "0.0.1" else "0.0.0"
        return PrimaryStartupRequest.newToken(currentUserId(), otherVersion)
    }

    private fun readOutcome(request: String): PrimaryStartupReceipt.Outcome? =
        PrimaryStartupReceipt.read(request, currentUserId(), BuildConfig.PRODUCT_VERSION, SystemClock.elapsedRealtime())

    private companion object {
        const val SETTINGS_TIMEOUT_MS = 8_000L
        const val TRANSIENT_READ_STATUS = "tekitTransientRead"
    }
}

internal class UnreadablePrimaryFixture(context: Context) {
    private val record = context.createDeviceProtectedStorageContext().filesDir.resolve(AppStateStore.FILE_NAME).toPath()
    private val backup = record.resolveSibling("${AppStateStore.FILE_NAME}.unreadable-primary-smoke")

    fun stage() {
        readFixtureRecord(record)
        stageRecord { Files.write(record, MALFORMED_RECORD, CREATE_NEW, WRITE) }
    }

    fun stageTransientRead(saved: ByteArray) {
        assertRestoredRecord(saved)
        stageRecord { Files.createDirectory(record) }
    }

    private fun stageRecord(createBlock: () -> Unit) {
        Files.move(record, backup)
        try {
            createBlock()
        } catch (failure: IOException) {
            try {
                Files.move(backup, record)
            } catch (restoreFailure: IOException) {
                failure.addSuppressed(restoreFailure)
            }
            throw failure
        }
    }

    fun readBackup(): ByteArray = readFixtureRecord(backup)

    fun assertMalformedRecord() {
        assertArrayEquals("Primary must preserve the malformed fixture bytes", MALFORMED_RECORD, Files.readAllBytes(record))
    }

    fun assertTransientReadBlock() {
        check(Files.isDirectory(record, NOFOLLOW_LINKS)) { "Expected the transient read fixture directory at $record" }
        Files.newDirectoryStream(record).use {
            check(!it.iterator().hasNext()) { "The transient read fixture directory must be empty: $record" }
        }
    }

    fun restore(saved: ByteArray) {
        val current = try {
            Files.readAllBytes(record)
        } catch (_: NoSuchFileException) {
            null
        }
        if (current != null) {
            check(current.contentEquals(MALFORMED_RECORD)) {
                "The product record no longer matches the malformed fixture. The original is preserved at $backup"
            }
            Files.delete(record)
        }
        Files.move(backup, record)
        assertRestoredRecord(saved)
    }

    fun restoreTransientRead(saved: ByteArray) {
        assertTransientReadBlock()
        Files.delete(record)
        Files.move(backup, record)
        assertRestoredRecord(saved)
    }

    fun assertRestoredRecord(saved: ByteArray) {
        assertArrayEquals("The restored fixture must match the saved bytes", saved, Files.readAllBytes(record))
    }

    private fun readFixtureRecord(path: Path): ByteArray {
        val bytes = Files.readAllBytes(path)
        val state = AppStateCodec.decodeCurrentRecord(bytes)
        assertFalse("The fixture must have a settled installer configuration", state.installerConfigPending)
        assertFalse("The fixture must have the saved automatic Activation preference off", state.config.autoActivation)
        return bytes
    }

    companion object {
        const val ARGUMENT = "unreadablePrimary"
        const val STATUS = "tekitUnreadablePrimary"
        private val MALFORMED_RECORD = "{\"tekitUnreadablePrimary\":".toByteArray(Charsets.UTF_8)
    }
}
