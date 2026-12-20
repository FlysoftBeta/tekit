package app.tekit.adb

import android.content.IIntentReceiver
import android.content.IIntentSender
import android.content.Intent
import android.content.IntentSender
import android.content.pm.IPackageInstallerSession
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Installs the pushed APK through the Android [PackageInstaller] API as shell (uid 2000).
 *
 * The session is created, written and committed by this process, so its owner is the shell uid:
 * the daemon's installer (uid 1000) is not involved. The session is created for the target user the
 * caller passes; the bootstrap passes the managed profile and installs the single base APK it
 * pushed. The daemon's framework install primitive supports base plus splits; this bootstrap
 * install does not. The raw `IPackageInstallerSession` binder is wrapped in the public
 * [PackageInstaller.Session] so `openWrite` speaks the version's write protocol.
 *
 * The commit result arrives through a local [IIntentSender]: a shell `app_process` has no
 * ActivityManager ProcessRecord, so it cannot receive the broadcast a normal caller would get.
 */
internal object ShellInstaller {
    /**
     * Installs the single base [apk] as [packageName] for [userId], replacing an installed copy
     * and allowing a downgrade. The caller passes the target user explicitly; the bootstrap passes
     * the managed profile. The session is created for that user; the global install whitelist is
     * the only installer setting consulted.
     */
    fun install(apk: File, packageName: String, userId: Int) {
        installSession(apk, packageName, userId, Endpoints.PACKAGE_INSTALLER_PACKAGE, replace = true)
    }

    /** Installs only for a newly created profile, using the shell package as the installer. */
    fun installForNewProfile(apk: File, packageName: String, userId: Int, shellPackage: String) {
        requireValidUserId(userId)
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        val existing = mapped("read the device's installed code for $packageName") {
            packageManager.getPackageInfo(
                packageName,
                MATCH_ANY_USER or PackageManager.MATCH_UNINSTALLED_PACKAGES,
                userId,
            )
        }
        if (existing == null) {
            installSession(apk, packageName, userId, shellPackage, replace = false)
            return
        }
        requireMatchingApk(apk, existing, packageName)
        val status = mapped("install the existing $packageName for work profile user $userId") {
            packageManager.installExistingPackageAsUser(packageName, userId, 0, PackageManager.INSTALL_REASON_USER)
        }
        if (status != INSTALL_SUCCEEDED) {
            throw BootstrapFailure("Android refused to install the existing $packageName in user $userId (status $status)")
        }
        val installed = mapped("read the installed $packageName for work profile user $userId") {
            packageManager.getPackageInfo(packageName, 0, userId)
        } ?: throw BootstrapFailure("Android did not report $packageName installed in work profile user $userId")
        requireMatchingApk(apk, installed, packageName)
    }

    private fun installSession(apk: File, packageName: String, userId: Int, installerPackage: String, replace: Boolean) {
        requireValidUserId(userId)
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        val installer = mapped("get the package installer") { packageManager.packageInstaller }
            ?: throw BootstrapFailure("the package installer is unavailable")

        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(apk.length())
        if (replace) allowReplaceAndDowngrade(params)

        val sessionId = mapped(
            "create the install session for user $userId as installer $installerPackage",
        ) {
            installer.createSession(params, installerPackage, userId)
        }
        val raw = mapped("open the install session") { installer.openSession(sessionId) }
            ?: throw BootstrapFailure("install session $sessionId is unavailable")
        val session = wrap(raw)
        val receiver = LocalIntentReceiver()
        try {
            session.openWrite(BASE_APK, 0, apk.length()).use { output ->
                apk.inputStream().use { input -> input.copyTo(output) }
                session.fsync(output)
            }
            session.commit(receiver.intentSender())
        } catch (failure: Exception) {
            abandon(session)
            if (failure is BootstrapFailure) {
                throw failure
            }
            throw BootstrapFailure(
                "could not write install session $sessionId: ${failure.describe()}",
                failure,
            )
        }
        try {
            receiver.await(packageName, userId)
        } catch (failure: Exception) {
            if (!replace) abandon(session)
            throw failure
        }
        Log.i(
            TAG,
            "installed $packageName for user $userId from ${apk.absolutePath} in session $sessionId",
        )
    }

    private fun requireMatchingApk(apk: File, info: PackageInfo, packageName: String) {
        val sourceDir = info.applicationInfo?.sourceDir
            ?: throw BootstrapFailure("the device's existing $packageName has no readable base APK")
        val matches = mapped("compare the requested and existing APKs for $packageName") {
            info.splitNames.isNullOrEmpty() && apk.sha256().contentEquals(File(sourceDir).sha256())
        }
        if (!matches) {
            throw BootstrapFailure("The device already has a different APK for $packageName. Use a deployment " +
                "package that matches the installed APK.")
        }
    }

    private fun File.sha256(): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val bytes = input.read(buffer)
                if (bytes < 0) break
                digest.update(buffer, 0, bytes)
            }
        }
        return digest.digest()
    }

    /** Wraps the raw session binder in the public type, whose byte protocol matches the release. */
    private fun wrap(raw: IPackageInstallerSession): PackageInstaller.Session {
        val constructor = try {
            PackageInstaller.Session::class.java
                .getDeclaredConstructor(IPackageInstallerSession::class.java)
                .apply { isAccessible = true }
        } catch (failure: ReflectiveOperationException) {
            throw BootstrapFailure(
                "this release has no PackageInstaller.Session(IPackageInstallerSession): " +
                    failure.describe(),
                failure,
            )
        }
        return try {
            constructor.newInstance(raw)
        } catch (failure: InvocationTargetException) {
            throw BootstrapFailure(
                "could not wrap the install session: " +
                    (failure.targetException ?: failure).describe(),
                failure,
            )
        } catch (failure: ReflectiveOperationException) {
            throw BootstrapFailure("could not wrap the install session: ${failure.describe()}", failure)
        }
    }

    /**
     * Sets the hidden `installFlags` so a rerun replaces the installed App and an older build can
     * be installed. A release that hides the field still installs; only the replace/downgrade
     * behaviour is lost, and the commit result reports any refusal.
     */
    private fun allowReplaceAndDowngrade(params: PackageInstaller.SessionParams) {
        try {
            val field = PackageInstaller.SessionParams::class.java.getDeclaredField("installFlags")
            field.isAccessible = true
            field.setInt(
                params,
                field.getInt(params) or INSTALL_REPLACE_EXISTING or INSTALL_ALLOW_DOWNGRADE,
            )
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not set the install flags: ${failure.describe()}")
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not set the install flags: ${failure.describe()}")
        }
    }

    private fun abandon(session: PackageInstaller.Session) {
        try {
            session.abandon()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not abandon the install session: ${failure.describe()}")
        }
    }

    private inline fun <T> mapped(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw mapFailure(what, failure.targetException ?: failure)
    } catch (failure: SecurityException) {
        throw mapFailure(what, failure)
    } catch (failure: RemoteException) {
        throw mapFailure(what, failure)
    } catch (failure: RuntimeException) {
        throw mapFailure(what, failure)
    } catch (failure: IOException) {
        throw mapFailure(what, failure)
    } catch (failure: LinkageError) {
        throw mapFailure(what, failure)
    }

    private fun mapFailure(what: String, failure: Throwable): BootstrapFailure {
        if (failure is BootstrapFailure) {
            return failure
        }
        val detail = if (failure is SecurityException) {
            "the shell uid is not allowed to $what: ${failure.describe()}"
        } else {
            "could not $what: ${failure.describe()}"
        }
        return BootstrapFailure(detail, failure)
    }

    /** Receives the session's commit result without being registered in ActivityManager. */
    private class LocalIntentReceiver {
        private val results = ArrayBlockingQueue<Intent>(1)

        private val sender = object : IIntentSender.Stub() {
            override fun send(
                code: Int,
                intent: Intent?,
                resolvedType: String?,
                whitelistToken: IBinder?,
                finishedReceiver: IIntentReceiver?,
                requiredPermission: String?,
                options: Bundle?,
            ) {
                results.offer(intent ?: Intent())
            }
        }

        fun intentSender(): IntentSender {
            val constructor = try {
                IntentSender::class.java
                    .getDeclaredConstructor(IIntentSender::class.java)
                    .apply { isAccessible = true }
            } catch (failure: ReflectiveOperationException) {
                throw BootstrapFailure(
                    "this release has no IntentSender(IIntentSender): ${failure.describe()}",
                    failure,
                )
            }
            return try {
                constructor.newInstance(sender)
            } catch (failure: InvocationTargetException) {
                throw BootstrapFailure(
                    "could not build the commit receiver: " +
                        (failure.targetException ?: failure).describe(),
                    failure,
                )
            } catch (failure: ReflectiveOperationException) {
                throw BootstrapFailure(
                    "could not build the commit receiver: ${failure.describe()}",
                    failure,
                )
            }
        }

        fun await(packageName: String, userId: Int) {
            val intent = results.poll(SESSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                ?: throw BootstrapFailure(
                    "installing $packageName for user $userId did not report a result within " +
                        "$SESSION_TIMEOUT_MS ms",
                )
            val status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE,
            )
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                ?: "no message"
            when (status) {
                PackageInstaller.STATUS_SUCCESS -> Unit
                PackageInstaller.STATUS_PENDING_USER_ACTION -> throw BootstrapFailure(
                    "installing $packageName for user $userId needs user confirmation " +
                        "(status $status): $message",
                )
                else -> throw BootstrapFailure(
                    "the install session refused $packageName for user $userId " +
                        "(status $status): $message",
                )
            }
        }
    }

    private const val TAG = "tekit-adb"
    private const val BASE_APK = "base.apk"
    private const val SESSION_TIMEOUT_MS = 120_000L
    private const val MATCH_ANY_USER = 0x00400000
    private const val INSTALL_SUCCEEDED = 1

    /** `PackageManager.INSTALL_REPLACE_EXISTING` / `INSTALL_ALLOW_DOWNGRADE`, hidden constants. */
    private const val INSTALL_REPLACE_EXISTING = 0x00000002
    private const val INSTALL_ALLOW_DOWNGRADE = 0x00000080
}
