package app.tekit.primary.apps

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.state.AppStateStore
import java.io.File
import java.util.regex.Pattern
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun profileInstallFollowsSystemPolicy() {
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString("profileInstallSmoke")
        assumeTrue(mode != null)
        require(mode == "true" || mode == "confirmed") { "Unknown profileInstallSmoke mode: $mode" }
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
        assertTrue(
            "The profile install smoke requires a debug APK",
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

            val fixture = checkNotNull(packages.getPackageArchiveInfo(apk.path, FIXTURE_INSPECTION_FLAGS)) {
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
            val application = checkNotNull(fixture.applicationInfo)
            assertEquals(FIXTURE_LABEL, application.nonLocalizedLabel?.toString())
            assertTrue("Fixture must be a debug APK", application.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            assertFalse("Fixture must have no code", application.flags and ApplicationInfo.FLAG_HAS_CODE != 0)
            assertTrue(
                "Fixture must request and define no permissions",
                fixture.requestedPermissions.isNullOrEmpty() && fixture.permissions.isNullOrEmpty(),
            )
            assertTrue(
                "Fixture must declare no Android components",
                fixture.activities.isNullOrEmpty() && fixture.receivers.isNullOrEmpty() &&
                    fixture.services.isNullOrEmpty() && fixture.providers.isNullOrEmpty(),
            )

            val prepared = InstallPackages.prepare(app, Uri.fromFile(apk))
            val receipt = try {
                assertEquals(FIXTURE_PACKAGE, prepared.base.packageName)
                assertEquals(FIXTURE_VERSION_CODE, prepared.base.versionCode)
                assertEquals(FIXTURE_VERSION_NAME, prepared.base.versionName)
                if (mode == "confirmed") {
                    assertConfirmedInstall(app, prepared, policy, admin, users, UiDevice.getInstance(instrumentation))
                    "confirmedByUser"
                } else {
                    assertBlockedInstall(app, prepared)
                    "blockedByPolicy"
                }
            } finally {
                prepared.close()
            }

            assertFalse("The profile install smoke finished with a Daemon connection", DaemonRegistry.isConnected())
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitProfileInstall", receipt) })
        } finally {
            apk.delete()
        }
    }

    private fun assertBlockedInstall(app: TekitApplication, prepared: PreparedInstall) {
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
        assertThrows(
            "PackageManager found the fixture after its install was blocked",
            PackageManager.NameNotFoundException::class.java,
        ) {
            app.packageManager.getPackageInfo(FIXTURE_PACKAGE, 0)
        }
        assertTrue(
            "ProfileApps listed the fixture after its install was blocked",
            ProfileApps.list(app).none { it.packageName == FIXTURE_PACKAGE },
        )
    }

    private fun assertConfirmedInstall(
        app: TekitApplication,
        prepared: PreparedInstall,
        policy: DevicePolicyManager,
        admin: ComponentName,
        users: UserManager,
        device: UiDevice,
    ) {
        val packages = app.packageManager
        val restriction = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
        assertTrue("The test administrator must own $restriction", policy.getUserRestrictions(admin).getBoolean(restriction))
        for (other in listOf(UserManager.DISALLOW_INSTALL_APPS, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)) {
            assertFalse("The test profile has an additional install restriction: $other", users.hasUserRestriction(other))
        }
        assertTrue(
            "Primary must declare the installation-source permission",
            Manifest.permission.REQUEST_INSTALL_PACKAGES in
                packages.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty(),
        )
        val installer = packages.getApplicationInfo(INSTALLER_PACKAGE, 0)
        assertTrue(
            "Expected the Google APIs system installer in the profile",
            installer.flags and ApplicationInfo.FLAG_SYSTEM != 0,
        )
        assertEquals(
            "The system installer must have INSTALL_PACKAGES",
            PackageManager.PERMISSION_GRANTED,
            packages.checkPermission(Manifest.permission.INSTALL_PACKAGES, INSTALLER_PACKAGE),
        )

        try {
            policy.clearUserRestriction(admin, restriction)
            assertFalse("Another policy source controls $restriction", users.hasUserRestriction(restriction))
            assertFalse("The confirmation test requires a fresh installation-source choice", packages.canRequestPackageInstalls())
            allowInstallSource(app, device)

            var confirmationShown = false
            val warning = try {
                runBlocking {
                    withTimeout(30_000) {
                        ProfileApps.install(app, prepared, prepared.plan.defaults) { intent ->
                            assertFalse("The session requested confirmation twice", confirmationShown)
                            openSystemActivity(app, intent, INSTALLER_PACKAGE)
                            requireObject(device, By.pkg(INSTALLER_PACKAGE).text(FIXTURE_LABEL), "fixture label")
                            val install = requireObject(
                                device,
                                By.pkg(INSTALLER_PACKAGE).clazz(Button::class.java)
                                    .text(Pattern.compile("Install", Pattern.CASE_INSENSITIVE)).clickable(true).enabled(true),
                                "installer confirmation button",
                            )
                            assertEquals("The system installer must be in the foreground", INSTALLER_PACKAGE, device.currentPackageName)
                            install.click()
                            confirmationShown = true
                        }
                    }
                }
            } catch (failure: ProfileInstallException) {
                throw AssertionError("${app.getString(failure.messageId)} (${failure.detail})", failure)
            } catch (failure: TimeoutCancellationException) {
                throw AssertionError("No final install result (confirmation tapped: $confirmationShown)", failure)
            }
            assertTrue("The install session must request system confirmation", confirmationShown)
            assertNull("Fixture installation returned a warning", warning)
            val installed = packages.getPackageInfo(FIXTURE_PACKAGE, 0)
            assertEquals(FIXTURE_VERSION_CODE.toLong(), installed.longVersionCode)
            assertEquals(FIXTURE_VERSION_NAME, installed.versionName)
            val listed = checkNotNull(ProfileApps.list(app).singleOrNull { it.packageName == FIXTURE_PACKAGE }) {
                "ProfileApps did not list one installed $FIXTURE_PACKAGE"
            }
            assertEquals(FIXTURE_LABEL, listed.label)
            assertEquals(FIXTURE_VERSION_NAME, listed.version)
        } finally {
            policy.addUserRestriction(admin, restriction)
        }
        assertTrue("The test administrator must restore $restriction", policy.getUserRestrictions(admin).getBoolean(restriction))
        assertTrue("The restored restriction must apply to the test profile", users.hasUserRestriction(restriction))
    }

    private fun allowInstallSource(app: TekitApplication, device: UiDevice) {
        val packages = app.packageManager
        val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", app.packageName, null))
        openSystemActivity(app, settings, SETTINGS_PACKAGE)
        try {
            val primaryLabel = packages.getApplicationLabel(app.applicationInfo).toString()
            requireObject(device, By.pkg(SETTINGS_PACKAGE).text(primaryLabel), "installation-source app label")
            requireObject(
                device,
                By.pkg(SETTINGS_PACKAGE).text("Allow from this source"),
                "installation-source preference",
            )
            device.waitForIdle(3_000)
            val toggle = By.pkg(SETTINGS_PACKAGE).checkable(true)
            val source = checkNotNull(device.findObjects(toggle).singleOrNull()) {
                "Expected one installation-source switch in Android Settings"
            }
            check(source.isEnabled && !source.isChecked) { "Expected an enabled, unchecked installation-source switch" }
            assertEquals("Android Settings must be in the foreground", SETTINGS_PACKAGE, device.currentPackageName)
            source.click()
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            while (!packages.canRequestPackageInstalls() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100)
            }
            check(packages.canRequestPackageInstalls()) {
                val checked = device.findObject(toggle)?.isChecked
                "Installation source not granted for ${app.packageName}, switch=$checked, foreground=${device.currentPackageName}"
            }
        } finally {
            if (device.currentPackageName == SETTINGS_PACKAGE) device.pressBack()
        }
    }

    private fun openSystemActivity(app: TekitApplication, intent: Intent, host: String) {
        val resolved = checkNotNull(app.packageManager.resolveActivity(intent, 0)?.activityInfo) {
            "No system activity resolved ${intent.action}; expected $host"
        }
        check(resolved.packageName == host && resolved.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) {
            "Expected ${intent.action} to resolve to system package $host, got ${resolved.packageName}"
        }
        app.startActivity(Intent(intent).setComponent(ComponentName(host, resolved.name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun requireObject(device: UiDevice, selector: BySelector, description: String): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 8_000)) {
            "Android did not show $description ($selector); foreground package: ${device.currentPackageName}"
        }

    private companion object {
        const val FIXTURE_PATH = "/data/local/tmp/tekit-install-fixture.apk"
        const val FIXTURE_PACKAGE = "app.tekit.fixture"
        const val FIXTURE_LABEL = "tekit install fixture"
        const val FIXTURE_VERSION_CODE = 1
        const val FIXTURE_VERSION_NAME = "1.0"
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val INSTALLER_PACKAGE = "com.google.android.packageinstaller"
        @Suppress("DEPRECATION")
        const val FIXTURE_INSPECTION_FLAGS = PackageManager.GET_SIGNATURES or PackageManager.GET_PERMISSIONS or
            PackageManager.GET_ACTIVITIES or PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or
            PackageManager.GET_PROVIDERS
    }
}
