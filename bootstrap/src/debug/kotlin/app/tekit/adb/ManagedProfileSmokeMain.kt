package app.tekit.adb

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.ServiceManager
import android.os.SystemClock
import android.os.SystemProperties
import android.os.UserHandle
import android.os.UserManager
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
            val scenario = args.getOrNull(1)
            val validArguments = when (scenario) {
                null -> args.size == 1
                STATUS_SHARING, LOCKED_PREFLIGHT, UNREADABLE_STATE, EXISTING_APK -> args.size == 2
                else -> false
            }
            check(args.firstOrNull() == FIXTURE_PATH && validArguments) { "Use the emulator test runner" }
            check(Process.myUid() == Endpoints.SHELL_UID) { "The test requires the ADB shell UID" }
            check(Build.VERSION.SDK_INT == 28 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                SystemProperties.get("ro.kernel.qemu") == "1"
            ) { "The test requires an Android 9 x86_64 emulator" }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            run(File(args[0]), scenario)
        } catch (failure: Throwable) {
            System.err.println("Managed profile smoke failed")
            failure.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }

    private fun run(apk: File, scenario: String?) {
        val system = ShellContext.systemContext()
        val shell = ShellContext.shellContext(system)
        val platform = AndroidProfilePlatform(shell)
        val packages = checkNotNull(IPackageManager.Stub.asInterface(ServiceManager.getService("package")))
        val keyguard = checkNotNull(shell.getSystemService(KeyguardManager::class.java))
        check(!keyguard.isDeviceSecure) {
            "The test requires an emulator without a lock-screen credential"
        }
        if (scenario != UNREADABLE_STATE && scenario != EXISTING_APK) checkNoDeployment(platform, packages)

        val fixture = checkNotNull(system.packageManager.getPackageArchiveInfo(apk.path, 0)) {
            "Cannot read the debug APK at ${apk.path}"
        }
        check(fixture.packageName == Endpoints.APP_PACKAGE &&
            checkNotNull(fixture.applicationInfo).flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) { "The fixture must be the tekit debug APK" }
        check(fixture.longVersionCode in 1L..Int.MAX_VALUE.toLong()) {
            "The fixture must have a valid Primary version code"
        }

        if (scenario == UNREADABLE_STATE) {
            val userId = ProvisionedProfile(platform).requireExistingProfile()
            try {
                PrimaryStartup(userId).open()
                error("Primary reported readiness with an unreadable product record")
            } catch (failure: BootstrapFailure) {
                if (failure.message != "Primary in user $userId could not prepare its product record") {
                    throw failure
                }
            }
            println("MANAGED_PROFILE_PREPARATION_FAILED_OK user=$userId")
            return
        }

        val mainInstallBefore = if (scenario == EXISTING_APK) {
            check(platform.readPointer() == null) { "The emulator has a deployment pointer" }
            checkNoTekitManagementInMainUser(shell, platform)
            readMainUserInstall(packages).also { installed ->
                check(installed.versionCode == fixture.longVersionCode && installed.versionName == fixture.versionName &&
                    apkSha256(File(installed.sourceDir)) == apkSha256(apk)
                ) { "The Main User base APK must match the staged APK" }
            }
        } else {
            null
        }

        var reinstallPreparations = 0
        val deployment = PrimaryDeployment(
            apk, system, shell,
            ensureOemReinstallWhitelist = { reinstallPreparations++ },
            applyPrimaryPermissions = { context, primary -> applyAndCheckPermissions(context, packages, primary) },
        )
        if (scenario == LOCKED_PREFLIGHT) {
            checkLockedPreflight(shell, keyguard, deployment)
            checkNoDeployment(platform, packages)
            println("MANAGED_PROFILE_LOCKED_OK user=${Endpoints.USER_ID}")
            return
        }

        val retained = ManagedProfilePackagePolicy.RETAINED.toSet()
        val mainSystemPackages = installedSystemPackages(packages, Endpoints.USER_ID)
        val expected = mainSystemPackages.intersect(retained)
        check(retained.size == 14 && "android" in expected && (mainSystemPackages - retained).isNotEmpty()) {
            "The system package inventory does not exercise retention and exclusion"
        }

        val statusSharing = scenario == STATUS_SHARING
        val singleDeployment = statusSharing || mainInstallBefore != null
        if (!singleDeployment) interruptFirstStart(apk, system, shell, platform)
        val created = deployment.deploy(
            appConfigBase64 = if (statusSharing) null else encodeConfig("""{"autoActivation":false}"""),
        )
        check(reinstallPreparations == 0) { "Initial profile startup must not reinstall Primary" }
        val targetUserId = if (singleDeployment) {
            ProvisionedProfile(platform).requireExistingProfile().also { userId ->
                check(userId == created.userId) { "The deployment pointer selected a different profile" }
            }
        } else {
            PrimaryStartup(created.userId).open()
            println("MANAGED_PROFILE_RELAUNCH_OK user=${created.userId}")
            val reinstalled = deployment.deploy(
                // Applying the default config on reinstall would turn autoActivation back on.
                appConfigBase64 = encodeConfig("{}"),
            )
            check(reinstallPreparations == 1) { "Expected one reinstall preparation for the existing profile" }
            check(reinstalled.userId == created.userId) { "The deployment pointer selected a different profile" }
            reinstalled.userId
        }
        checkInstalledSystemPackages(packages, targetUserId, retained, expected)
        if (mainInstallBefore != null) {
            checkFailedSessionCleanup(shell, packages, targetUserId)
            check(created.sourceDir == mainInstallBefore.sourceDir) {
                "Primary must use the preinstalled Main User base APK"
            }
            check(readMainUserInstall(packages) == mainInstallBefore) {
                "The Main User installation changed during Primary deployment"
            }
            checkNoTekitManagementInMainUser(shell, platform)
            println("MANAGED_PROFILE_EXISTING_APK_OK user=$targetUserId")
        } else {
            check(packages.getPackageInfo(Endpoints.APP_PACKAGE, 0, Endpoints.USER_ID) == null) {
                "tekit is unexpectedly installed for Main User"
            }
            checkProfileOnlyApk(apk)
            if (!statusSharing) println("MANAGED_PROFILE_REINSTALL_OK user=$targetUserId")
        }
        println(
            "MANAGED_PROFILE_SMOKE_OK user=$targetUserId retained=${expected.size} " +
                "primaryVersionCode=${deployment.versionCode}",
        )
    }

    private fun interruptFirstStart(apk: File, system: Context, shell: Context, platform: AndroidProfilePlatform) {
        val interruption = BootstrapFailure("Fixture stopped before first start")
        val stopBeforeStart = object : ProfilePlatform by platform {
            override fun startAndAwaitReady(userId: Int): Boolean {
                check(platform.readPointer() == userId.toString())
                check(platform.userInfo(userId)?.initialized == false)
                check(platform.profileOwner(userId) == EXPECTED_PROFILE_OWNER && platform.isTekitAdminActive(userId))
                throw interruption
            }
        }
        val first = PrimaryDeployment(
            apk, system, shell,
            ensureOemReinstallWhitelist = { error("Unexpected reinstall before first start") },
            applyPrimaryPermissions = { _, _ -> error("Unexpected grants before first start") },
            profilePlatform = stopBeforeStart,
        )
        try {
            first.deploy()
            error("Deployment succeeded before the first profile start")
        } catch (failure: BootstrapFailure) {
            if (failure !== interruption) throw failure
        }
        println("MANAGED_PROFILE_START_INTERRUPTED user=${platform.readPointer()}")
    }

    /** The Main User preflight must see shared code even when only Primary is installed. */
    private fun checkProfileOnlyApk(apk: File) {
        val digest = apkSha256(apk)
        ShellInstaller.preflightNewProfile(Endpoints.APP_PACKAGE, digest)
        val different = (if (digest.first() == '0') "1" else "0") + digest.drop(1)
        try {
            ShellInstaller.preflightNewProfile(Endpoints.APP_PACKAGE, different)
            error("Package preflight missed the APK installed only in the work profile")
        } catch (failure: BootstrapFailure) {
            if (failure.message?.startsWith("The device already has a different APK for ") != true) throw failure
        }
    }

    private fun checkNoDeployment(platform: AndroidProfilePlatform, packages: IPackageManager) {
        check(platform.readPointer() == null) { "The emulator has a deployment pointer" }
        check(
            packages.getPackageInfo(
                Endpoints.APP_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES, Endpoints.USER_ID,
            ) == null,
        ) { "The emulator has tekit package state" }
    }

    private data class MainUserInstall(
        val sourceDir: String,
        val uid: Int,
        val versionCode: Long,
        val versionName: String?,
        val firstInstallTime: Long,
        val lastUpdateTime: Long,
    )

    private fun readMainUserInstall(packages: IPackageManager): MainUserInstall {
        val info = checkNotNull(packages.getPackageInfo(Endpoints.APP_PACKAGE, 0, Endpoints.USER_ID)) {
            "tekit must be installed for Main User"
        }
        val app = checkNotNull(info.applicationInfo) { "Missing Main User application info" }
        check(!info.hasSplitApks && app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            "The Main User installation must be the tekit debug base APK"
        }
        val sourceDir = checkNotNull(app.sourceDir?.takeIf { it.isNotBlank() }) {
            "Missing Main User base APK path"
        }
        return MainUserInstall(
            sourceDir, app.uid, info.longVersionCode, info.versionName, info.firstInstallTime, info.lastUpdateTime,
        )
    }

    /** Exercise cleanup on an empty profile session without submitting any package. */
    private fun checkFailedSessionCleanup(shell: Context, packages: IPackageManager, userId: Int) {
        val installer = checkNotNull(packages.packageInstaller)
        val sessions = shell.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = installer.createSession(params, shell.packageName, userId)
        check(sessions.getSessionInfo(id)?.sessionId == id) { "Android did not expose the created session" }
        val interrupted = BootstrapFailure("Fixture stopped before wrapping the session")
        try {
            openCreatedInstallSession(
                id,
                open = installer::openSession,
                wrap = { throw interrupted },
                close = { it.close() },
                abandon = installer::abandonSession,
            )
        } catch (failure: BootstrapFailure) {
            if (failure !== interrupted || failure.suppressed.isNotEmpty()) throw failure
        }
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (sessions.getSessionInfo(id) != null) {
            check(SystemClock.elapsedRealtime() < deadline) { "Install session $id survived the failed open" }
            SystemClock.sleep(100L)
        }
    }

    private fun checkNoTekitManagementInMainUser(shell: Context, platform: AndroidProfilePlatform) {
        val policy = checkNotNull(shell.getSystemService(DevicePolicyManager::class.java))
        check(platform.profileOwner(Endpoints.USER_ID)?.substringBefore('/') != Endpoints.APP_PACKAGE)
        check(!policy.isDeviceOwnerApp(Endpoints.APP_PACKAGE))
        check(!platform.isTekitAdminActive(Endpoints.USER_ID))
    }

    private fun checkLockedPreflight(shell: Context, keyguard: KeyguardManager, deployment: PrimaryDeployment) {
        val users = checkNotNull(shell.getSystemService(UserManager::class.java))
        val mainUser = UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE)
        val deadline = SystemClock.elapsedRealtime() + LOCKED_READINESS_TIMEOUT_MS
        while (!(users.isUserRunning(mainUser) && users.isUserUnlocked(mainUser) && keyguard.isKeyguardLocked)) {
            check(SystemClock.elapsedRealtime() < deadline) {
                "Expected the keyguard with unlocked Main User storage. " +
                    "running=${users.isUserRunning(mainUser)} unlocked=${users.isUserUnlocked(mainUser)} " +
                    "keyguardLocked=${keyguard.isKeyguardLocked}"
            }
            SystemClock.sleep(LOCKED_READINESS_POLL_MS)
        }

        try {
            deployment.deploy()
            error("Primary deployment succeeded while the lock screen was showing")
        } catch (failure: BootstrapFailure) {
            if (failure.message != "Unlock Main User ${Endpoints.USER_ID} and dismiss the lock screen before Bootstrap.") {
                throw failure
            }
        }
    }

    private fun encodeConfig(config: String): String = Base64.getEncoder().encodeToString(config.toByteArray())

    private fun applyAndCheckPermissions(shell: Context, packages: IPackageManager, primary: InstalledPrimary) {
        val userId = primary.userId
        val uid = packages.getPackageUid(Endpoints.APP_PACKAGE, 0, userId)
        check(uid > 0) { "tekit is missing for work profile user $userId" }
        val user = UserHandle.getUserHandleForUid(uid)
        val users = checkNotNull(shell.getSystemService(UserManager::class.java))
        val appOps = checkNotNull(shell.getSystemService(AppOpsManager::class.java))
        val restriction = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
        val installSource = "android:request_install_packages"
        check(users.getUserRestrictions(user).getBoolean(restriction)) {
            "The test requires Android's default work profile restriction on external app installation"
        }
        val modeBefore = appOps.checkOpNoThrow(installSource, uid, Endpoints.APP_PACKAGE)

        ShellPermissions.applyToPrimary(shell, primary)

        check(users.getUserRestrictions(user).getBoolean(restriction)) {
            "The work profile external app installation restriction changed"
        }
        check(appOps.checkOpNoThrow(installSource, uid, Endpoints.APP_PACKAGE) == modeBefore) {
            "The restricted work profile's installation source AppOp changed"
        }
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
    private const val STATUS_SHARING = "--status-sharing"
    private const val EXISTING_APK = "--existing-apk"
    private const val LOCKED_PREFLIGHT = "--locked-preflight"
    private const val UNREADABLE_STATE = "--unreadable-state"
    private const val LOCKED_READINESS_TIMEOUT_MS = 15_000L
    private const val LOCKED_READINESS_POLL_MS = 100L
}
