package app.tekit.primary.apps

import android.app.admin.DevicePolicyManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.UserManager
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.state.AppStateStore
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class ProfileInstallInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    @Suppress("DEPRECATION")
    fun profilePolicyBlocksFixtureInstallWithoutConfirmation() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("profileInstallSmoke") == "true")
        val profileUser = checkNotNull(arguments.getString("managedProfileUser")?.toIntOrNull()) {
            "Profile install smoke requires an integer managedProfileUser argument"
        }
        assertTrue("Expected a managedProfileUser greater than zero", profileUser > 0)
        assertEquals("Instrumentation must run in the requested profile", profileUser, currentUserId())
        assertTrue(
            "Profile install smoke requires an Android 9 x86_64 emulator",
            Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"),
        )

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TekitApplication
        val policy = checkNotNull(app.getSystemService(DevicePolicyManager::class.java))
        assertTrue("Tekit must own the test profile", policy.isProfileOwnerApp(app.packageName))
        assertFalse("The test requires an unaffiliated Profile Owner", policy.isAffiliatedUser)
        assertEquals("Tekit must run as Primary", RuntimeRole.PRIMARY, app.role)
        assertFalse("The profile install smoke requires no Daemon connection", DaemonRegistry.isConnected())

        val storage = app.createDeviceProtectedStorageContext()
        val saved = AppStateStore(File(storage.filesDir, AppStateStore.FILE_NAME)).readSharedPreferences()
        assertEquals("The original Bootstrap preference must survive reinstall", false, saved?.autoActivation)

        val packages = app.packageManager
        val users = checkNotNull(app.getSystemService(UserManager::class.java))
        assertTrue(
            "The work profile must have DISALLOW_INSTALL_UNKNOWN_SOURCES",
            users.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES),
        )
        assertFalse(
            "The work profile must disallow Tekit as an installation source",
            packages.canRequestPackageInstalls(),
        )
        assertThrows(
            "Fixture is already installed in the profile",
            PackageManager.NameNotFoundException::class.java,
        ) {
            packages.getPackageInfo(FIXTURE_PACKAGE, 0)
        }

        val apk = File.createTempFile("profile-install-", ".apk", app.cacheDir)
        try {
            val source = instrumentation.uiAutomation.executeShellCommand("cat $FIXTURE_PATH")
            ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                apk.outputStream().use { output -> input.copyTo(output) }
            }

            val fixture = checkNotNull(packages.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)) {
                "Cannot read the fixture APK copied from $FIXTURE_PATH"
            }
            val testPackage = packages.getPackageInfo(
                instrumentation.context.packageName,
                PackageManager.GET_SIGNATURES,
            )
            val fixtureSigners = fixture.signatures.orEmpty().toSet()
            assertEquals(FIXTURE_PACKAGE, fixture.packageName)
            assertTrue(
                "Fixture APK must have the same signing certificate as the instrumentation APK",
                fixtureSigners.isNotEmpty() && fixtureSigners == testPackage.signatures.orEmpty().toSet(),
            )

            val prepared = InstallPackages.prepare(app, Uri.fromFile(apk))
            try {
                assertEquals(FIXTURE_PACKAGE, prepared.base.packageName)
                assertEquals(FIXTURE_VERSION_CODE, prepared.base.versionCode)
                assertEquals(FIXTURE_VERSION_NAME, prepared.base.versionName)
                val blocked = assertThrows(ProfileInstallException::class.java) {
                    runBlocking {
                        withTimeout(30_000) {
                            ProfileApps.install(app, prepared, prepared.plan.defaults) {
                                throw AssertionError("Profile policy must block the install before asking for confirmation")
                            }
                        }
                    }
                }
                assertEquals(R.string.install_source_restricted, blocked.messageId)
            } finally {
                prepared.close()
            }

            assertThrows(
                "PackageManager found the fixture after its install was blocked",
                PackageManager.NameNotFoundException::class.java,
            ) {
                packages.getPackageInfo(FIXTURE_PACKAGE, 0)
            }
            assertTrue(
                "ProfileApps listed the fixture after its install was blocked",
                ProfileApps.list(app).none { it.packageName == FIXTURE_PACKAGE },
            )
            assertFalse("The profile install smoke finished with a Daemon connection", DaemonRegistry.isConnected())

            instrumentation.sendStatus(2, Bundle().apply { putString("tekitProfileInstall", "blockedByPolicy") })
        } finally {
            apk.delete()
        }
    }

    private companion object {
        const val FIXTURE_PATH = "/data/local/tmp/tekit-install-fixture.apk"
        const val FIXTURE_PACKAGE = "app.tekit.fixture"
        const val FIXTURE_VERSION_CODE = 1
        const val FIXTURE_VERSION_NAME = "1.0"
    }
}
