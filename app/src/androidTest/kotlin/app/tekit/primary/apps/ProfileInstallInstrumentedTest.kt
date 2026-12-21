package app.tekit.primary.apps

import android.Manifest
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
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
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.tekit.BuildConfig
import app.tekit.DockActivity
import app.tekit.InstallActivity
import app.tekit.OutsideInstallActivity
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.dock.assertFloatingDock
import app.tekit.dock.files.assertDockOpensFromFiles
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.ManagedProfileDeletionCompletion
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.primary.bootstrap.UnreadablePrimaryFixture
import app.tekit.protocol.Endpoints
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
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
    val timeout: Timeout = Timeout.seconds(
        if (InstrumentationRegistry.getArguments().getString("profileInstallSmoke") == "true") 150L else 120L,
    )

    @Test
    @Suppress("DEPRECATION")
    fun profileInstallFollowsSystemPolicy() {
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString("profileInstallSmoke")
        assumeTrue(mode != null)
        require(mode in setOf("true", "confirmed", "online")) { "Unknown profileInstallSmoke mode: $mode" }
        val online = mode == "online"
        val unreadablePrimary = arguments.getString(UnreadablePrimaryFixture.ARGUMENT)
        val stageUnreadablePrimary = unreadablePrimary == "stage"
        require(unreadablePrimary == null || (mode == "true" && stageUnreadablePrimary)) {
            "Staging an unreadable Primary record requires the blocked install smoke"
        }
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
        val ownApk = File(app.applicationInfo.sourceDir).inputStream().use {
            ApkStream.read(it, readTekitVersion = true)
        }
        assertEquals(BuildConfig.VERSION_CODE.toLong(), ownApk.manifest.versionCode)
        assertEquals(BuildConfig.VERSION_NAME, ownApk.manifest.versionName)
        assertEquals(BuildConfig.PRODUCT_VERSION, ownApk.productVersion)
        if (!online) {
            assertFalse("The profile install smoke requires no Daemon connection", DaemonRegistry.isConnected())
        }

        val storage = app.createDeviceProtectedStorageContext()
        val saved = AppStateCodec.decodeCurrentRecord(File(storage.filesDir, AppStateStore.FILE_NAME).readBytes())
        assertFalse("Bootstrap must finish first-run configuration before reporting readiness", saved.installerConfigPending)
        assertEquals("The original Bootstrap preference must survive reinstall", false, saved.config.autoActivation)
        val skipCompanion = online || arguments.getString("installCompanion") == "false"
        val expectedCompanionSetup = if (skipCompanion) {
            CompanionSetupIntent.MANUAL_ONLY
        } else {
            CompanionSetupIntent.PENDING
        }
        assertEquals(
            "Primary must save the first-install Companion choice",
            expectedCompanionSetup,
            saved.companionSetupIntent,
        )
        assertFalse("The fixture must start without a confirmed Companion installation", saved.companionInstalled)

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

            val fixtureUri = Uri.fromFile(apk)
            val prepared = InstallPackages.prepare(app, fixtureUri)
            val receipt = try {
                assertNull("The fixture must start absent in the profile", prepared.installedProfileVersion)
                assertEquals(FIXTURE_PACKAGE, prepared.base.packageName)
                assertEquals(FIXTURE_VERSION_CODE.toLong(), prepared.base.longVersionCode)
                assertEquals(FIXTURE_VERSION_NAME, prepared.base.versionName)
                if (online) {
                    assertOnlineInstall(app, prepared)
                    "installedThroughDaemon"
                } else if (mode == "confirmed") {
                    val installerPackage = checkNotNull(arguments.getString("systemInstaller")) {
                        "Confirmed profile install smoke requires a systemInstaller argument"
                    }
                    require(installerPackage in SYSTEM_INSTALLER_PACKAGES) {
                        "Unsupported systemInstaller package: $installerPackage"
                    }
                    assertConfirmedInstall(
                        app, fixtureUri, prepared, policy, admin, users, UiDevice.getInstance(instrumentation),
                        installerPackage,
                    )
                    "confirmedByUser"
                } else {
                    assertBlockedInstall(app, prepared)
                    "blockedByPolicy"
                }
            } finally {
                prepared.close()
            }

            if (online) {
                val runtime = app.primaryRuntime
                val daemonPid = checkNotNull(runtime.snapshot.daemonStatus).pid
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("tekitProfileInstall", receipt)
                    putString("tekitManagedProfileDelete", "user=$profileUser daemonPid=$daemonPid")
                })
                // Android can end this process before the RPC returns. The host verifies the Daemon
                // log, process exit, profile absence and pointer independently.
                val deletion = runBlocking { runtime.deleteManagedProfile() }
                assertEquals(ManagedProfileDeletionCompletion.Deleted, deletion)
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("tekitManagedProfileDeleteResult", "deleted")
                })
                return
            }

            val filesDockSource = if (mode == "true") {
                val device = UiDevice.getInstance(instrumentation)
                val dockSource = assertOfflineUi(app, device)
                assertOutsideAppsActions(
                    app, device, fixtureUri, prepared.base,
                    expectAutomaticCompanionSetup = expectedCompanionSetup == CompanionSetupIntent.PENDING,
                )
                dockSource
            } else null

            assertFalse("The profile install smoke finished with a Daemon connection", DaemonRegistry.isConnected())
            if (stageUnreadablePrimary) UnreadablePrimaryFixture(app).stage()
            instrumentation.sendStatus(2, Bundle().apply {
                putString("tekitProfileInstall", receipt)
                when (mode) {
                    "confirmed" -> {
                        putString("tekitInstallRecreation", "passed")
                        putString("tekitProfileUninstall", "passed")
                    }
                    "true" -> {
                        putString("tekitOfflineUi", "passed")
                        putString("tekitFilesDock", "passed")
                        putString("tekitFilesDockSource", checkNotNull(filesDockSource))
                        putString("tekitFloatingDock", "passed")
                        putString("tekitOutsideActions", "passed")
                    }
                }
                if (skipCompanion && mode == "true") putString("tekitCompanionOptOut", "passed")
                if (stageUnreadablePrimary) putString(UnreadablePrimaryFixture.STATUS, "staged")
            })
        } finally {
            apk.delete()
        }
    }

    private fun assertOnlineInstall(app: TekitApplication, prepared: PreparedInstall) {
        fun allowlistEntries() = Settings.Global
            .getString(app.contentResolver, Endpoints.INSTALL_WHITELIST_KEY)
            .orEmpty().split(';').map(String::trim)

        val runtime = app.primaryRuntime
        runBlocking {
            withTimeout(INSTALL_RESULT_TIMEOUT_MS) {
                while (!runtime.daemonReady) delay(100)
            }
            assertFalse("The fixture must start outside the install allowlist", FIXTURE_PACKAGE in allowlistEntries())
            withTimeout(INSTALL_RESULT_TIMEOUT_MS) {
                runtime.profileInstall.install(prepared, prepared.plan.defaults) {
                    throw AssertionError("A ready Daemon must install without the local confirmation path")
                }
            }
            assertTrue("The fixture was not added to the install allowlist", FIXTURE_PACKAGE in allowlistEntries())
            assertFixtureInstalled(app)
        }
    }

    private fun assertBlockedInstall(app: TekitApplication, prepared: PreparedInstall) {
        val blocked = assertThrows(ProfileInstallException::class.java) {
            runBlocking {
                withTimeout(INSTALL_RESULT_TIMEOUT_MS) {
                    ProfileInstall.install(app, prepared, prepared.plan.defaults) {
                        throw AssertionError("Profile policy must block the install before asking for confirmation")
                    }
                }
            }
        }
        assertEquals(ProfileInstallFailure.SOURCE_RESTRICTED, blocked.reason)
        assertFixtureAbsent(app, "the blocked install")
    }

    private fun assertOfflineUi(app: TekitApplication, device: UiDevice): String {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun label(id: Int): BySelector = By.pkg(app.packageName).text(app.getString(id))
        fun shown(id: Int): UiObject2 = requireObject(device, label(id), app.getString(id))
        fun checkAction(id: Int, enabled: Boolean) {
            // Compose can expose the text and the tappable control as separate nodes.
            val nodes = generateSequence(shown(id)) { it.parent }.take(6).toList()
            val control = nodes.firstOrNull { it.isClickable || it.className == Button::class.java.name }
            val description = nodes.joinToString(" / ") {
                "${it.className} clickable=${it.isClickable} enabled=${it.isEnabled}"
            }
            assertEquals("${app.getString(id)} ($description)", enabled, control?.isEnabled)
        }
        fun assertOfflineDock() {
            checkAction(R.string.dock_console, enabled = true)
            assertFalse(device.hasObject(label(R.string.dock_unavailable)))
            assertFalse(device.hasObject(label(R.string.dock_close_all)))
        }

        val settings = instrumentation.startActivitySync(
            Intent(app, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as SettingsActivity
        try {
            shown(R.string.tab_apps).click()
            shown(R.string.apps_tab_mine).click()
            shown(R.string.apps_inside_title)
            checkAction(R.string.action_install_package, enabled = true)
            val testApp = instrumentation.context.applicationInfo
            val uninstall = app.getString(
                R.string.apps_inside_uninstall_action,
                app.packageManager.getApplicationLabel(testApp),
                testApp.packageName,
            )
            requireObject(
                device,
                By.pkg(app.packageName).desc(uninstall).clickable(true).enabled(true),
                "in-profile uninstall control for ${testApp.packageName}",
            )
            assertFalse("My Apps showed the Daemon notice", device.hasObject(label(R.string.daemon_notice)))

            shown(R.string.apps_tab_outside).click()
            shown(R.string.daemon_notice)
            shown(R.string.apps_outside_empty)
            checkAction(R.string.apps_outside_choose_package, enabled = false)

            shown(R.string.apps_tab_system).click()
            checkAction(R.string.apps_update_list_action, enabled = false)
            shown(R.string.daemon_notice)
            assertFalse("System Apps reported an empty catalogue offline", device.hasObject(label(R.string.apps_system_empty)))

            shown(R.string.apps_tab_mine).click()
            shown(R.string.apps_inside_title)

            val dock = instrumentation.startActivitySync(
                Intent(app, DockActivity::class.java)
                    .setAction(Intent.ACTION_ASSIST)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as DockActivity
            try {
                assertOfflineDock()
            } finally {
                instrumentation.runOnMainSync { dock.finish() }
            }
            shown(R.string.apps_inside_title)
            val filesDockSource = assertDockOpensFromFiles(settings, device) {
                assertOfflineDock()
                assertFalse("Dock from Files requires no Daemon connection", DaemonRegistry.isConnected())
            }
            shown(R.string.apps_inside_title)
            assertFloatingDock(app, device, ::assertOfflineDock)
            shown(R.string.apps_inside_title)
            return filesDockSource
        } finally {
            instrumentation.runOnMainSync { settings.finish() }
        }
    }

    private fun assertConfirmedInstall(
        app: TekitApplication,
        fixtureUri: Uri,
        prepared: PreparedInstall,
        policy: DevicePolicyManager,
        admin: ComponentName,
        users: UserManager,
        device: UiDevice,
        installerPackage: String,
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
        val installer = packages.getApplicationInfo(installerPackage, 0)
        assertEquals("Expected the configured system installer in the profile", installerPackage, installer.packageName)
        assertTrue(
            "Expected $installerPackage to be an enabled system app in the profile",
            installer.enabled && installer.flags and ApplicationInfo.FLAG_SYSTEM != 0,
        )
        assertEquals(
            "The system installer must have INSTALL_PACKAGES",
            PackageManager.PERMISSION_GRANTED,
            packages.checkPermission(Manifest.permission.INSTALL_PACKAGES, installerPackage),
        )

        try {
            policy.clearUserRestriction(admin, restriction)
            assertFalse("Another policy source controls $restriction", users.hasUserRestriction(restriction))
            assertFalse("The confirmation test requires a fresh installation-source choice", packages.canRequestPackageInstalls())
            allowInstallSource(app, device)
            assertOutsideInstallOffline(app, fixtureUri, device)
            assertInstallActivity(app, fixtureUri, device, installerPackage)
            assertFixtureInstalled(app)
            assertEquals(
                PackageVersion(FIXTURE_VERSION_NAME, FIXTURE_VERSION_CODE.toLong()),
                preparedVersion(app, fixtureUri, InstallTarget.MANAGED_PROFILE),
            )
            assertNull(
                "Main User preview inherited the profile's installed version",
                preparedVersion(app, fixtureUri, InstallTarget.MAIN_USER),
            )
            assertUninstallAndReinstallInMyApps(app, prepared, device, installerPackage)
            assertFixtureInstalled(app)
        } finally {
            policy.addUserRestriction(admin, restriction)
        }
        assertTrue("The test administrator must restore $restriction", policy.getUserRestrictions(admin).getBoolean(restriction))
        assertTrue("The restored restriction must apply to the test profile", users.hasUserRestriction(restriction))
    }

    private fun preparedVersion(app: TekitApplication, uri: Uri, target: InstallTarget): PackageVersion? {
        val prepared = InstallPackages.prepare(app, uri, target)
        return try {
            prepared.installedProfileVersion
        } finally {
            prepared.close()
        }
    }

    private fun assertOutsideInstallOffline(app: TekitApplication, fixtureUri: Uri, device: UiDevice) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(Intent.ACTION_VIEW, fixtureUri, app, OutsideInstallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            requireObject(device, By.pkg(app.packageName).text(FIXTURE_LABEL), "Outside install fixture")
            requireObject(
                device,
                By.pkg(app.packageName).text(app.getString(R.string.install_open_tekit)),
                "Offline outside install action",
            )
            for (id in listOf(R.string.install_action_install, R.string.apps_register)) {
                assertFalse(device.hasObject(By.pkg(app.packageName).text(app.getString(id))))
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun assertInstallActivity(
        app: TekitApplication,
        fixtureUri: Uri,
        device: UiDevice,
        installerPackage: String,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var activity = instrumentation.startActivitySync(
            Intent(Intent.ACTION_VIEW, fixtureUri, app, InstallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as InstallActivity
        fun shown(text: String, description: String): UiObject2 =
            requireObject(device, By.pkg(app.packageName).text(text), description)

        fun assertInstallActivityFocused() {
            var focused = false
            instrumentation.runOnMainSync {
                focused = activity.lifecycle.currentState == Lifecycle.State.RESUMED && activity.hasWindowFocus()
            }
            assertTrue("The current InstallActivity must be resumed and focused", focused)
        }

        fun tapAction(id: Int, description: String) {
            val label = shown(app.getString(id), description)
            val control = checkNotNull(generateSequence(label) { it.parent }.take(6).firstOrNull { it.isClickable }) {
                "$description must have a clickable control"
            }
            assertTrue("$description must be enabled", control.isEnabled)
            assertInstallActivityFocused()
            control.click()
        }

        try {
            shown(FIXTURE_LABEL, "Tekit install fixture label")
            shown(app.getString(R.string.install_package_name, FIXTURE_PACKAGE), "Tekit install fixture package")
            shown(
                app.getString(R.string.install_version, FIXTURE_VERSION_NAME, FIXTURE_VERSION_CODE),
                "Tekit install fixture version",
            )
            for (id in listOf(R.string.install_open_tekit, R.string.apps_register)) {
                assertFalse(device.hasObject(By.pkg(app.packageName).text(app.getString(id))))
            }
            tapAction(R.string.install_action_install, "Tekit Install action")
            val originalCancel = requireFixtureInstallerButton(device, installerPackage, "Cancel", "Initial install")
            activity = recreateInstallActivity(activity)
            val cancel = requireFixtureInstallerButton(device, installerPackage, "Cancel", "Install after recreation")
            assertEquals("The same system confirmation must survive recreation", originalCancel, cancel)
            cancel.click()

            // Tekit can append the system installer's reason on a new line.
            val cancelled = Pattern.quote(app.getString(R.string.install_cancelled))
            requireObject(
                device,
                By.pkg(app.packageName).text(Pattern.compile("$cancelled(?:\n.*)?", Pattern.DOTALL)),
                "Tekit cancelled installation result after recreation",
            )
            assertInstallActivityFocused()
            val done = app.getString(R.string.install_done)
            assertFalse("Tekit showed success after cancellation", device.hasObject(By.pkg(app.packageName).text(done)))
            assertFixtureAbsent(app, "installation cancellation")

            tapAction(R.string.install_retry, "Tekit Retry action")
            requireFixtureInstallerButton(device, installerPackage, "Install", "Install retry").click()
            requireObject(
                device,
                By.pkg(app.packageName).text(done),
                "Tekit successful installation result after retry",
                timeoutMs = INSTALL_RESULT_TIMEOUT_MS,
            )
            assertInstallActivityFocused()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun recreateInstallActivity(original: InstallActivity): InstallActivity {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        val taskId = original.taskId
        val created = CountDownLatch(1)
        var recreated: InstallActivity? = null
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is InstallActivity && activity !== original &&
                activity.taskId == taskId && original.isDestroyed
            ) {
                recreated = activity
                created.countDown()
            }
        }
        try {
            instrumentation.runOnMainSync {
                lifecycle.addLifecycleCallback(callback)
                original.recreate()
            }
            assertTrue(
                "Android did not recreate InstallActivity while confirmation was open",
                created.await(8, TimeUnit.SECONDS),
            )
            return checkNotNull(recreated)
        } finally {
            instrumentation.runOnMainSync { lifecycle.removeLifecycleCallback(callback) }
        }
    }

    private fun requireFixtureInstallerButton(
        device: UiDevice,
        installerPackage: String,
        buttonText: String,
        operation: String,
    ): UiObject2 {
        requireObject(device, By.pkg(installerPackage).text(FIXTURE_LABEL), "$operation fixture label")
        val button = requireObject(
            device,
            By.pkg(installerPackage).clazz(Button::class.java)
                .text(Pattern.compile(Pattern.quote(buttonText), Pattern.CASE_INSENSITIVE)).clickable(true).enabled(true),
            "$operation $buttonText button",
        )
        assertEquals("The system installer must be in the foreground", installerPackage, device.currentPackageName)
        return button
    }

    private fun installFixtureWithConfirmation(
        app: TekitApplication,
        prepared: PreparedInstall,
        device: UiDevice,
        installerPackage: String,
        operation: String,
    ) {
        var confirmationShown = false
        val result = try {
            runBlocking {
                withTimeout(INSTALL_RESULT_TIMEOUT_MS) {
                    ProfileInstall.install(app, prepared, prepared.plan.defaults) { intent ->
                        assertFalse("$operation requested confirmation twice", confirmationShown)
                        app.startActivity(systemActivityIntent(app, intent, installerPackage).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        requireFixtureInstallerButton(device, installerPackage, "Install", operation).click()
                        confirmationShown = true
                    }
                }
            }
        } catch (failure: ProfileInstallException) {
            throw AssertionError("$operation failed: ${failure.reason} (${failure.detail})", failure)
        } catch (failure: TimeoutCancellationException) {
            throw AssertionError("No final result for $operation (confirmation tapped: $confirmationShown)", failure)
        }
        assertTrue("$operation must request system confirmation", confirmationShown)
        assertNull("$operation failed to write expansion files", result.expansionFailure)
    }

    private fun assertFixtureAbsent(app: TekitApplication, operation: String) {
        assertThrows(
            "PackageManager found $FIXTURE_PACKAGE after $operation",
            PackageManager.NameNotFoundException::class.java,
        ) {
            app.packageManager.getPackageInfo(FIXTURE_PACKAGE, 0)
        }
        val inventory = runBlocking { ProfileApps.read(app).getOrThrow() }
        assertFalse("Inventory retained $FIXTURE_PACKAGE after $operation", inventory.isInstalled(FIXTURE_PACKAGE))
        assertTrue(inventory.apps.none { it.packageName == FIXTURE_PACKAGE })
    }

    private fun assertFixtureInstalled(app: TekitApplication) {
        val installed = app.packageManager.getPackageInfo(FIXTURE_PACKAGE, 0)
        assertEquals(FIXTURE_VERSION_CODE.toLong(), installed.longVersionCode)
        assertEquals(FIXTURE_VERSION_NAME, installed.versionName)
        val inventory = runBlocking { ProfileApps.read(app).getOrThrow() }
        assertTrue(inventory.isInstalled(FIXTURE_PACKAGE))
        assertTrue("Primary must be present in the full inventory", inventory.isInstalled(app.packageName))
        assertTrue("My Apps must exclude Primary", inventory.apps.none { it.packageName == app.packageName })
        val listed = checkNotNull(inventory.apps.singleOrNull { it.packageName == FIXTURE_PACKAGE }) {
            "ProfileApps did not list one installed $FIXTURE_PACKAGE"
        }
        assertEquals(FIXTURE_LABEL, listed.label)
        assertEquals(FIXTURE_VERSION_NAME, listed.version)
    }

    @Suppress("DEPRECATION")
    private fun assertUninstallAndReinstallInMyApps(
        app: TekitApplication,
        prepared: PreparedInstall,
        device: UiDevice,
        installerPackage: String,
    ) {
        systemActivityIntent(app, ProfileApps.uninstallIntent(FIXTURE_PACKAGE), installerPackage)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val settings = instrumentation.startActivitySync(
            Intent(app, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as SettingsActivity
        try {
            val apps = By.pkg(app.packageName).text(app.getString(R.string.tab_apps))
            requireObject(device, apps, "Primary Apps destination").click()
            val mine = By.pkg(app.packageName).text(app.getString(R.string.apps_tab_mine))
            requireObject(device, mine, "My Apps tab").click()
            val myApps = By.pkg(app.packageName).text(app.getString(R.string.apps_inside_title))
            requireObject(device, myApps, "My Apps page")

            val summary = app.getString(R.string.apps_package_version, FIXTURE_PACKAGE, FIXTURE_VERSION_NAME)
            val combined = "$FIXTURE_LABEL, $summary"
            val fixturePackage = By.pkg(app.packageName).text(exactText(summary, combined))
            val fixtureLabel = By.pkg(app.packageName).text(exactText(FIXTURE_LABEL, combined))
            requireObject(device, fixturePackage, "My Apps fixture package and version")
            requireObject(device, fixtureLabel, "My Apps fixture label")
            val action = app.getString(R.string.apps_inside_uninstall_action, FIXTURE_LABEL, FIXTURE_PACKAGE)
            val uninstall = requireObject(
                device, By.pkg(app.packageName).desc(action).clickable(true).enabled(true), "fixture uninstall button",
            )
            assertEquals("Primary must be in the foreground", app.packageName, device.currentPackageName)
            uninstall.click()

            requireObject(device, By.pkg(installerPackage).text(FIXTURE_LABEL), "system uninstall fixture label")
            val confirmUninstall = requireObject(
                device,
                By.pkg(installerPackage).res("android", "button1").clazz(Button::class.java)
                    .text(Pattern.compile("OK|Uninstall", Pattern.CASE_INSENSITIVE)).clickable(true).enabled(true),
                "system uninstall confirmation button",
            )
            assertEquals("The system uninstaller must be in the foreground", installerPackage, device.currentPackageName)
            confirmUninstall.click()

            val uninstallDone = app.getString(R.string.apps_inside_uninstall_done)
            val uninstallPresent = app.getString(R.string.apps_inside_uninstall_present)
            val outcome = requireObject(
                device,
                By.pkg(app.packageName).text(exactText(
                    uninstallDone,
                    uninstallPresent,
                    app.getString(R.string.apps_inside_uninstall_unknown),
                    app.getString(R.string.apps_inside_uninstall_cancelled),
                    app.getString(R.string.apps_inside_uninstall_failed),
                )),
                "My Apps uninstall outcome for $FIXTURE_PACKAGE",
            )
            assertEquals("My Apps must confirm uninstall of $FIXTURE_PACKAGE", uninstallDone, outcome.text)
            assertTrue(
                "My Apps still displays $FIXTURE_PACKAGE after uninstall",
                device.wait(Until.gone(fixturePackage), 8_000) == true,
            )
            assertFixtureAbsent(app, "uninstall")

            val tasks = checkNotNull(app.getSystemService(ActivityManager::class.java))
            val settingsTask = checkNotNull(tasks.appTasks.singleOrNull { it.taskInfo?.id == settings.taskId }) {
                "Cannot find the original Primary SettingsActivity task"
            }
            // Keep My Apps in the background until the installer reports a completed session.
            var movedToBack = false
            instrumentation.runOnMainSync { movedToBack = settings.moveTaskToBack(true) }
            assertTrue("Cannot background the original My Apps page for reinstall", movedToBack)
            installFixtureWithConfirmation(app, prepared, device, installerPackage, "Reinstall")
            settingsTask.moveToFront()
            requireObject(device, myApps, "My Apps page after reinstall")
            requireObject(device, fixturePackage, "reinstalled fixture package and version on My Apps")
            requireObject(device, fixtureLabel, "reinstalled fixture label on My Apps")
            var originalSettingsResumed = false
            instrumentation.runOnMainSync {
                originalSettingsResumed = settings.lifecycle.currentState == Lifecycle.State.RESUMED && settings.hasWindowFocus()
            }
            assertTrue("The original Primary SettingsActivity must be resumed and focused after reinstall", originalSettingsResumed)
            requireObject(device, By.pkg(app.packageName).text(uninstallDone), "the completed uninstall result")
            assertFalse(
                "An earlier successful uninstall was reported as still installed after reinstall",
                device.hasObject(By.pkg(app.packageName).text(uninstallPresent)),
            )
        } finally {
            instrumentation.runOnMainSync { settings.finish() }
        }
    }

    private fun exactText(vararg texts: String): Pattern = Pattern.compile(texts.joinToString("|") { Pattern.quote(it) })

    private fun allowInstallSource(app: TekitApplication, device: UiDevice) {
        val packages = app.packageManager
        val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", app.packageName, null))
        app.startActivity(systemActivityIntent(app, settings, SETTINGS_PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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

    private fun systemActivityIntent(context: Context, intent: Intent, host: String): Intent {
        val resolved = checkNotNull(context.packageManager.resolveActivity(intent, 0)?.activityInfo) {
            "No system activity resolved ${intent.action}; expected $host"
        }
        check(resolved.packageName == host && resolved.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) {
            "Expected ${intent.action} to resolve to system package $host, got ${resolved.packageName}"
        }
        return Intent(intent).setComponent(ComponentName(host, resolved.name))
    }

    private fun requireObject(
        device: UiDevice,
        selector: BySelector,
        description: String,
        timeoutMs: Long = 8_000L,
    ): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), timeoutMs)) {
            val host = device.currentPackageName
            val visible = if (host != null && (host in SYSTEM_INSTALLER_PACKAGES || host == Endpoints.APP_PACKAGE)) {
                device.findObjects(By.pkg(host)).mapNotNull { it.text ?: it.contentDescription }.take(20)
            } else emptyList()
            "Android did not show $description ($selector); foreground package: $host, labels: $visible"
        }

    private companion object {
        const val INSTALL_RESULT_TIMEOUT_MS = 30_000L
        const val FIXTURE_PATH = "/data/local/tmp/tekit-install-fixture.apk"
        const val FIXTURE_PACKAGE = "app.tekit.fixture"
        const val FIXTURE_LABEL = "tekit install fixture"
        const val FIXTURE_VERSION_CODE = 1
        const val FIXTURE_VERSION_NAME = "1.0"
        const val SETTINGS_PACKAGE = "com.android.settings"
        val SYSTEM_INSTALLER_PACKAGES = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")
        @Suppress("DEPRECATION")
        const val FIXTURE_INSPECTION_FLAGS = PackageManager.GET_SIGNATURES or PackageManager.GET_PERMISSIONS or
            PackageManager.GET_ACTIVITIES or PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or
            PackageManager.GET_PROVIDERS
    }
}
