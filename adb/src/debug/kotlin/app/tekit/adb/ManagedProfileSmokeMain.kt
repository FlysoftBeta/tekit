package app.tekit.adb

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.ApplicationInfo
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.ServiceManager
import android.os.SystemProperties
import app.tekit.protocol.Endpoints
import java.io.File
import java.util.Base64
import kotlin.system.exitProcess

/** Shell entry for the disposable Android 9 managed profile test. */
object ManagedProfileSmokeMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        try {
            val statusSharing = args.getOrNull(1) == "--status-sharing"
            check(args.firstOrNull() == FIXTURE_PATH && args.size == (if (statusSharing) 2 else 1)) {
                "Use the emulator test runner"
            }
            check(Process.myUid() == Endpoints.SHELL_UID) { "The test requires the ADB shell UID" }
            check(Build.VERSION.SDK_INT == 28 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                SystemProperties.get("ro.kernel.qemu") == "1"
            ) { "The test requires an Android 9 x86_64 emulator" }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            run(File(args[0]), statusSharing)
        } catch (failure: Throwable) {
            System.err.println("Managed profile smoke failed")
            failure.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }

    private fun run(apk: File, statusSharing: Boolean) {
        val system = ShellContext.systemContext()
        val shell = ShellContext.shellContext(system)
        val platform = AndroidProfilePlatform(shell)
        val packages = checkNotNull(IPackageManager.Stub.asInterface(ServiceManager.getService("package")))
        check(!checkNotNull(shell.getSystemService(KeyguardManager::class.java)).isDeviceSecure) {
            "The test requires an emulator without a lock-screen credential"
        }
        requireMainUserUnlocked(shell)
        check(platform.readPointer() == null) { "The emulator has a deployment pointer" }
        check(
            packages.getPackageInfo(
                Endpoints.APP_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES, Endpoints.USER_ID,
            ) == null,
        ) { "The emulator already has tekit package state" }

        val fixture = checkNotNull(system.packageManager.getPackageArchiveInfo(apk.path, 0)) {
            "Cannot read the debug APK at ${apk.path}"
        }
        check(fixture.packageName == Endpoints.APP_PACKAGE &&
            checkNotNull(fixture.applicationInfo).flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) { "The fixture must be the tekit debug APK" }
        val versionCode = Math.toIntExact(fixture.longVersionCode)
        check(versionCode > 0) { "The fixture must have a valid Primary version code" }

        val retained = ManagedProfilePackagePolicy.RETAINED.toSet()
        val mainSystemPackages = installedSystemPackages(packages, Endpoints.USER_ID)
        val expected = mainSystemPackages.intersect(retained)
        check(retained.size == 14 && "android" in expected && (mainSystemPackages - retained).isNotEmpty()) {
            "The system package inventory does not exercise retention and exclusion"
        }

        val profiles = ProvisionedProfile(platform)
        val target = holdDeploymentWakeLock(shell, warn = System.err::println) { requireWakeLock ->
            val created = profiles.installPrimary(requireWakeLock) { userId, freshProfile ->
                check(freshProfile) { "The first deployment must create the profile" }
                ShellInstaller.installForNewProfile(apk, Endpoints.APP_PACKAGE, userId, shell.packageName)
                installedSourceDir(packages, fixture, userId)
            }
            requireWakeLock()
            ShellPermissions.grantStorage(created.userId)
            checkStoragePermissions(packages, created.userId)
            awaitPrimaryStartup(created.userId, versionCode, statusSharing)

            val reused = profiles.installPrimary(requireWakeLock) { userId, freshProfile ->
                check(!freshProfile) { "The deployment pointer did not select the existing profile" }
                check(userId == created.userId) { "The deployment pointer selected a different profile" }
                if (statusSharing) {
                    created.sourceDir
                } else {
                    ShellInstaller.install(apk, Endpoints.APP_PACKAGE, userId)
                    installedSourceDir(packages, fixture, userId)
                }
            }
            if (!statusSharing) {
                requireWakeLock()
                ShellPermissions.grantStorage(reused.userId)
                checkStoragePermissions(packages, reused.userId)
                awaitPrimaryStartup(reused.userId, versionCode, statusSharing)
            }
            checkInstalledSystemPackages(packages, reused.userId, retained, expected)
            check(packages.getPackageInfo(Endpoints.APP_PACKAGE, 0, Endpoints.USER_ID) == null) {
                "tekit is unexpectedly installed for Main User"
            }
            reused
        }
        if (!statusSharing) println("MANAGED_PROFILE_REINSTALL_OK user=${target.userId}")
        println(
            "MANAGED_PROFILE_SMOKE_OK user=${target.userId} retained=${expected.size} primaryVersionCode=$versionCode",
        )
    }

    private fun awaitPrimaryStartup(userId: Int, versionCode: Int, statusSharing: Boolean) {
        val startup = PrimaryStartup(userId, versionCode)
        val activity = if (statusSharing) ".sharing.testfixture.StatusSharingPrimaryLauncherActivity" else ".SettingsActivity"
        val result = ShellCommands.startApp(
            "${Endpoints.APP_PACKAGE}/$activity",
            extras = buildList {
                add(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST to startup.request)
                if (!statusSharing) {
                    val config = """{"autoActivation":false}""".toByteArray()
                    add(Endpoints.EXTRA_INSTALLER_APP_CONFIG to Base64.getEncoder().encodeToString(config))
                }
            },
            userId = userId,
        )
        val output = result.output
        check(result.succeeded && !output.contains("Status: timeout") && !output.contains("Error:")) {
            "Could not start Primary in work profile user $userId " +
                "(exit=${result.exitCode}, timedOut=${result.timedOut})\n$output"
        }
        startup.awaitReceipt()
    }

    private fun checkStoragePermissions(packages: IPackageManager, userId: Int) {
        val installed = checkNotNull(
            packages.getPackageInfo(Endpoints.APP_PACKAGE, PackageManager.GET_PERMISSIONS, userId),
        ) { "tekit is missing for work profile user $userId" }
        val requestedPermissions = checkNotNull(installed.requestedPermissions) {
            "tekit has no requested permissions for work profile user $userId"
        }
        val permissionFlags = checkNotNull(installed.requestedPermissionsFlags) {
            "tekit has no permission flags for work profile user $userId"
        }
        for (permission in listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            val index = requestedPermissions.indexOf(permission)
            check(index >= 0 && (permissionFlags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) {
                "tekit was not granted $permission for work profile user $userId"
            }
        }
    }

    private fun installedSourceDir(packages: IPackageManager, fixture: PackageInfo, userId: Int): String {
        val installed = checkNotNull(packages.getPackageInfo(Endpoints.APP_PACKAGE, 0, userId)) {
            "tekit is missing for work profile user $userId"
        }
        val application = checkNotNull(installed.applicationInfo)
        check(installed.longVersionCode == fixture.longVersionCode && application.enabled) {
            "The installed APK for work profile user $userId does not match the enabled fixture"
        }
        return checkNotNull(application.sourceDir)
    }

    private fun installedSystemPackages(packages: IPackageManager, userId: Int): Set<String> =
        checkNotNull(packages.getInstalledPackages(0, userId)).list
            .map { it as PackageInfo }
            .filter { checkNotNull(it.applicationInfo).flags and ApplicationInfo.FLAG_SYSTEM != 0 }
            .map { it.packageName }
            .toSet()

    private fun checkInstalledSystemPackages(
        packages: IPackageManager,
        userId: Int,
        retained: Set<String>,
        expected: Set<String>,
    ) {
        val actual = installedSystemPackages(packages, userId)
        val missing = (expected - actual).sorted()
        val unexpected = (actual - retained).sorted()
        check(missing.isEmpty() && unexpected.isEmpty()) {
            "Work profile user $userId system packages: missing=$missing; unexpected=$unexpected"
        }
    }

    private const val FIXTURE_PATH = "/data/local/tmp/tekit-managed-profile-smoke.apk"
}
