package app.tekit.adb

import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.net.LocalServerSocket
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/** Deploys the tekit APK to Primary and reports the verified deployment. */
internal class PrimaryDeployment(
    private val apk: File,
    private val systemContext: Context,
    private val shellContext: Context,
    private val ensureOemReinstallWhitelist: () -> Unit,
    private val applyPrimaryPermissions: (Context, InstalledPrimary) -> Unit = ShellPermissions::applyToPrimary,
    private val profilePlatform: ProfilePlatform = AndroidProfilePlatform(shellContext),
) {
    val versionCode: Int = BuildConfig.VERSION_CODE

    fun deploy(appConfigBase64: String? = null, installCompanion: Boolean = true): InstalledPrimary =
        deploymentLock().use {
            val (installed, receipt) = holdDeploymentWakeLock(shellContext, warn = ::warnWakeLock) { requireWakeLock ->
                requireMainUserUnlocked(shellContext)
                requireWakeLock()
                val metadata = ApkMetadata.read(systemContext.packageManager, apk.path)
                if (metadata.packageName != Endpoints.APP_PACKAGE) {
                    throw BootstrapFailure("Expected an ${Endpoints.APP_PACKAGE} APK, got ${metadata.packageName}")
                }
                val stagedApkSha256 = metadata.sha256
                Log.i(
                    TAG,
                    "APK ${metadata.packageName} versionCode=$versionCode " +
                        "versionName=${BuildConfig.VERSION_NAME} size=${metadata.size}",
                )
                requireMainUserUnlocked(shellContext)
                requireWakeLock()
                val profiles = ProvisionedProfile(profilePlatform)
                val primary = profiles.installPrimary(
                    expectedSha256 = stagedApkSha256,
                    requireWakeLock = requireWakeLock,
                    preflightNewProfile = {
                        ShellInstaller.preflightNewProfile(Endpoints.APP_PACKAGE, stagedApkSha256)
                    },
                    readInstalledPrimary = ::readInstalledPrimary,
                ) { userId, freshProfile ->
                    if (freshProfile) {
                        ShellInstaller.installForNewProfile(
                            apk, Endpoints.APP_PACKAGE, userId, shellContext.packageName,
                            expectedSha256 = stagedApkSha256,
                        )
                    } else {
                        ensureOemReinstallWhitelist()
                        ShellInstaller.install(apk, Endpoints.APP_PACKAGE, userId, expectedSha256 = stagedApkSha256)
                    }
                }
                Log.i(
                    TAG,
                    "verified ${Endpoints.APP_PACKAGE} in user ${primary.userId} versionCode=$versionCode at " +
                        primary.sourceDir,
                )
                requireWakeLock()
                applyPrimaryPermissions(shellContext, primary)
                requireMainUserUnlocked(shellContext)
                requireWakeLock()
                appConfigBase64?.let {
                    Log.i(TAG, "passing the installer appConfig extra (${it.length} base64 chars)")
                }
                PrimaryStartup(primary.userId).open(appConfigBase64, installCompanion)
                requireWakeLock()
                val receipt = primaryDeploymentReceipt(primary, stagedApkSha256, ::readInstalledPrimary) {
                    ShellPermissions.verifyPrimary(shellContext, primary)
                    requireMainUserUnlocked(shellContext)
                    profiles.requireSelectedProfileReady(primary.userId)
                }
                primary to receipt
            }
            System.out.println(receipt)
            System.out.flush()
            installed
        }

    private fun deploymentLock(): LocalServerSocket = try {
        LocalServerSocket("${Endpoints.APP_PACKAGE}.primary-deployment")
    } catch (failure: IOException) {
        throw BootstrapFailure("Could not reserve the device's Primary deployment lock (${failure.describe()})", failure)
    }

    private fun warnWakeLock(message: String) {
        Log.w(TAG, message)
        System.err.println("$TAG: $message")
    }

    private fun installedPackageInfo(userId: Int): PackageInfo {
        val packageManager = try {
            IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not get the package service: ${failure.describe()}",
                failure,
            )
        } ?: throw BootstrapFailure("the package service is unavailable")
        val info: PackageInfo? = try {
            packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0, userId)
        } catch (failure: RemoteException) {
            throw BootstrapFailure(
                "the package service failed while looking up ${Endpoints.APP_PACKAGE} in " +
                    "user $userId: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "the shell uid is not allowed to look up ${Endpoints.APP_PACKAGE} in user " +
                    "$userId: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not look up ${Endpoints.APP_PACKAGE} in user $userId: ${failure.describe()}",
                failure,
            )
        }
        return info ?: throw BootstrapFailure(
            "${Endpoints.APP_PACKAGE} is not installed for user $userId",
        )
    }

    private fun readInstalledPrimary(userId: Int): InstalledPrimaryApk {
        val info = installedPackageInfo(userId)
        requireTekitAndroidVersion("installed APK in user $userId", info.longVersionCode, info.versionName)
        val application = info.applicationInfo
            ?: throw BootstrapFailure("${Endpoints.APP_PACKAGE} has no application info for user $userId")
        if (!application.enabled) {
            throw BootstrapFailure("${Endpoints.APP_PACKAGE} is disabled in user $userId")
        }
        val sourceDir = application.sourceDir
        if (sourceDir.isNullOrBlank()) {
            throw BootstrapFailure("${Endpoints.APP_PACKAGE} in user $userId has no APK source directory")
        }
        return InstalledPrimaryApk(sourceDir, info.hasSplitApks)
    }

    private companion object {
        const val TAG = "tekit-adb"
    }
}
