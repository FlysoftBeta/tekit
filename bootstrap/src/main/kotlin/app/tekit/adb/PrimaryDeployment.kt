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

/** Deploys the tekit APK to Primary and reports its startup receipt. */
internal class PrimaryDeployment(
    private val apk: File,
    systemContext: Context,
    private val shellContext: Context,
) {
    val versionCode: Int

    init {
        val metadata = ApkMetadata.read(systemContext.packageManager, apk.path)
        if (metadata.packageName != Endpoints.APP_PACKAGE) {
            throw BootstrapFailure("Expected an ${Endpoints.APP_PACKAGE} APK, got ${metadata.packageName}")
        }
        versionCode = metadata.versionCode
        Log.i(
            TAG,
            "APK ${metadata.packageName} versionCode=$versionCode " +
                "versionName=${metadata.versionName} size=${metadata.size} md5=${metadata.md5} " +
                "signature=${metadata.signature}",
        )
    }

    /** [observePermissions] captures the initial state and returns a check to run after the grants. */
    fun deploy(
        appConfigBase64: String? = null,
        page: PrimaryPage = PrimaryPage.Settings,
        beforeInstall: ((userId: Int, freshProfile: Boolean) -> Unit)? = null,
        observePermissions: ((userId: Int) -> (() -> Unit))? = null,
    ): InstalledPrimary {
        val installed = deploymentLock().use {
            holdDeploymentWakeLock(shellContext, warn = ::warnWakeLock) { requireWakeLock ->
                requireMainUserUnlocked(shellContext)
                val profiles = ProvisionedProfile(AndroidProfilePlatform(shellContext))
                val primary = profiles.installPrimary(requireWakeLock) { userId, freshProfile ->
                    beforeInstall?.invoke(userId, freshProfile)
                    if (freshProfile) {
                        ShellInstaller.installForNewProfile(
                            apk, Endpoints.APP_PACKAGE, userId, shellContext.packageName,
                        )
                    } else {
                        ShellInstaller.install(apk, Endpoints.APP_PACKAGE, userId)
                    }
                    verifyInstalledPrimary(userId)
                }
                requireWakeLock()
                val verifyPermissions = observePermissions?.invoke(primary.userId)
                ShellPermissions.applyToPrimary(shellContext, primary)
                verifyPermissions?.invoke()
                requireMainUserUnlocked(shellContext)
                requireWakeLock()
                appConfigBase64?.let {
                    Log.i(TAG, "passing the installer appConfig extra (${it.length} base64 chars)")
                }
                PrimaryStartup(primary.userId, versionCode).open(page, appConfigBase64)
                primary
            }
        }
        System.out.println("$TAG: primary-ready user=${installed.userId} versionCode=$versionCode")
        System.out.flush()
        return installed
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

    private fun verifyInstalledPrimary(userId: Int): String {
        val info = installedPackageInfo(userId)
        if (info.longVersionCode != versionCode.toLong()) {
            throw BootstrapFailure(
                "installed APK in user $userId has versionCode ${info.longVersionCode}; expected $versionCode",
            )
        }
        val application = info.applicationInfo
            ?: throw BootstrapFailure("${Endpoints.APP_PACKAGE} has no application info for user $userId")
        if (!application.enabled) {
            throw BootstrapFailure("${Endpoints.APP_PACKAGE} is disabled in user $userId")
        }
        val sourceDir = application.sourceDir
        if (sourceDir.isNullOrBlank()) {
            throw BootstrapFailure("${Endpoints.APP_PACKAGE} in user $userId has no APK source directory")
        }
        Log.i(
            TAG,
            "installed ${Endpoints.APP_PACKAGE} in user $userId versionCode=${info.longVersionCode} at $sourceDir",
        )
        return sourceDir
    }

    private companion object {
        const val TAG = "tekit-adb"
    }
}
