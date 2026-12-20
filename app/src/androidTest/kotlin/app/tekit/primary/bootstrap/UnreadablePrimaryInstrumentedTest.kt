package app.tekit.primary.bootstrap

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import java.io.IOException
import java.nio.file.Files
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

    @Test
    fun settingsKeepsUnreadableRecordAndWithholdsPreferences() {
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString(UnreadablePrimaryFixture.ARGUMENT)
        assumeTrue(mode != null)
        require(mode == "verify") { "Unknown unreadablePrimary verification mode: $mode" }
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

        val instrumentation = InstrumentationRegistry.getInstrumentation()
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
        try {
            fixture.assertMalformedRecord()
            val runtime = app.primaryRuntime
            val settings = instrumentation.startActivitySync(
                Intent(app, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as SettingsActivity
            try {
                val device = UiDevice.getInstance(instrumentation)
                val selector = By.pkg(app.packageName).textStartsWith("无法解析 ${AppStateStore.FILE_NAME}")
                val error = checkNotNull(device.wait(Until.findObject(selector), 8_000)) {
                    "Primary Settings did not show the preparation failure. Foreground package was ${device.currentPackageName}"
                }
                assertTrue("Settings must explain preservation", error.text.contains("原文件已保留"))
                assertFalse("Settings must omit the parser input", error.text.contains("tekitUnreadablePrimary"))
                assertFalse("Primary must leave the product record unready", runtime.configLoaded)
                assertNull("An unready Primary must withhold shared preferences", runtime.sharedPrimaryPreferences)
                fixture.assertMalformedRecord()
            } finally {
                instrumentation.runOnMainSync { settings.finish() }
            }
        } finally {
            fixture.restore(saved)
        }
        instrumentation.sendStatus(2, Bundle().apply { putString(UnreadablePrimaryFixture.STATUS, "preserved") })
    }
}

internal class UnreadablePrimaryFixture(context: Context) {
    private val record = context.createDeviceProtectedStorageContext().filesDir.resolve(AppStateStore.FILE_NAME).toPath()
    private val backup = record.resolveSibling("${AppStateStore.FILE_NAME}.unreadable-primary-smoke")

    fun stage() {
        readFixtureRecord(record)
        Files.move(record, backup)
        try {
            Files.write(record, MALFORMED_RECORD, CREATE_NEW, WRITE)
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
        assertArrayEquals("The restored fixture must match the saved bytes", saved, Files.readAllBytes(record))
    }

    private fun readFixtureRecord(path: Path): ByteArray {
        val bytes = Files.readAllBytes(path)
        val state = AppStateCodec.decodeCurrentRecord(bytes)
        assertFalse("The fixture must have the saved automatic Activation preference off", state.config.autoActivation)
        return bytes
    }

    companion object {
        const val ARGUMENT = "unreadablePrimary"
        const val STATUS = "tekitUnreadablePrimary"
        private val MALFORMED_RECORD = "{\"tekitUnreadablePrimary\":".toByteArray(Charsets.UTF_8)
    }
}
