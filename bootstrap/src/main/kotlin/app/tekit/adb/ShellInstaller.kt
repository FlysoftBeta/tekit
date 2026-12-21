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
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal fun requireValidUserId(userId: Int) {
    require(userId in Endpoints.USER_ID..Endpoints.MAX_USER_ID) {
        "the user id $userId is outside ${Endpoints.USER_ID}..${Endpoints.MAX_USER_ID}"
    }
}

/** Checks the bytes streamed to the session against the digest from APK preflight. */
internal fun copyVerifiedApk(
    input: InputStream,
    output: OutputStream,
    expectedSize: Long,
    expectedSha256: String,
) {
    val sha256 = MessageDigest.getInstance("SHA-256")
    val size = DigestInputStream(input, sha256).copyTo(output)
    if (size != expectedSize) {
        throw BootstrapFailure(
            "the staged APK size changed during installation (expected $expectedSize bytes, copied $size)",
        )
    }
    if (sha256.digest().lowercaseHex() != expectedSha256) {
        throw BootstrapFailure("the staged APK SHA-256 differs from the APK checked before installation")
    }
}

internal fun <Raw : Any, Session : Any> openCreatedInstallSession(
    sessionId: Int,
    open: (Int) -> Raw?,
    wrap: (Raw) -> Session,
    close: (Raw) -> Unit,
    abandon: (Int) -> Unit,
): Session = try {
    val raw = open(sessionId) ?: throw BootstrapFailure("install session $sessionId is unavailable")
    try {
        wrap(raw)
    } catch (failure: Throwable) {
        cleanupAfterFailure(failure) { close(raw) }
        throw failure
    }
} catch (failure: Throwable) {
    cleanupAfterFailure(failure) { abandon(sessionId) }
    throw failure
}

private inline fun cleanupAfterFailure(failure: Throwable, cleanup: () -> Unit) {
    try {
        cleanup()
    } catch (cleanupFailure: Throwable) {
        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
    }
}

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
    fun install(apk: File, packageName: String, userId: Int, expectedSha256: String) {
        installSession(
            apk, packageName, userId, Endpoints.PACKAGE_INSTALLER_PACKAGE, expectedSha256, replace = true,
        )
    }

    /** Checks the device's shared package code before creating a work profile. */
    fun preflightNewProfile(packageName: String, expectedSha256: String) {
        readMatchingExistingApk(packageService(), packageName, Endpoints.USER_ID, expectedSha256)
    }

    /** Installs only for a newly created profile, using the shell package as the installer. */
    fun installForNewProfile(
        apk: File,
        packageName: String,
        userId: Int,
        shellPackage: String,
        expectedSha256: String,
    ) {
        requireValidUserId(userId)
        val packageManager = packageService()
        if (readMatchingExistingApk(packageManager, packageName, userId, expectedSha256) == null) {
            installSession(apk, packageName, userId, shellPackage, expectedSha256, replace = false)
            return
        }
        val status = mapped("install the existing $packageName for work profile user $userId") {
            packageManager.installExistingPackageAsUser(packageName, userId, 0, PackageManager.INSTALL_REASON_USER)
        }
        if (status != INSTALL_SUCCEEDED) {
            throw BootstrapFailure("Android refused to install the existing $packageName in user $userId (status $status)")
        }
    }

    private fun installSession(
        apk: File,
        packageName: String,
        userId: Int,
        installerPackage: String,
        expectedSha256: String,
        replace: Boolean,
    ) {
        requireValidUserId(userId)
        val packageManager = packageService()
        val installer = mapped("get the package installer") { packageManager.packageInstaller }
            ?: throw BootstrapFailure("the package installer is unavailable")

        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val apkSize = apk.length()
        params.setAppPackageName(packageName)
        params.setSize(apkSize)
        if (replace) allowReplaceAndDowngrade(params)

        val receiver = LocalIntentReceiver()
        val sessionId = mapped(
            "create the install session for user $userId as installer $installerPackage",
        ) {
            installer.createSession(params, installerPackage, userId)
        }
        openCreatedInstallSession(
            sessionId,
            open = { mapped("open the install session") { installer.openSession(it) } },
            wrap = ::wrap,
            close = { it.close() },
            abandon = installer::abandonSession,
        ).use { session ->
            try {
                session.openWrite(BASE_APK, 0, apkSize).use { output ->
                    apk.inputStream().use { input -> copyVerifiedApk(input, output, apkSize, expectedSha256) }
                    session.fsync(output)
                }
                session.commit(receiver.intentSender())
            } catch (failure: Throwable) {
                cleanupAfterFailure(failure) { session.abandon() }
                if (failure is BootstrapFailure || failure !is Exception) throw failure
                throw BootstrapFailure(
                    "could not write install session $sessionId: ${failure.describe()}",
                    failure,
                )
            }
            try {
                receiver.await(packageName, userId)
            } catch (failure: Exception) {
                if (!replace) cleanupAfterFailure(failure) { session.abandon() }
                throw failure
            }
        }
        Log.i(
            TAG,
            "installed $packageName for user $userId from ${apk.absolutePath} in session $sessionId",
        )
    }

    private fun packageService(): IPackageManager =
        IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")

    private fun readMatchingExistingApk(
        packageManager: IPackageManager,
        packageName: String,
        userId: Int,
        expectedSha256: String,
    ): PackageInfo? = mapped("read the device's installed code for $packageName") {
        packageManager.getPackageInfo(
            packageName,
            MATCH_ANY_USER or PackageManager.MATCH_UNINSTALLED_PACKAGES,
            userId,
        )
    }?.also { requireMatchingApk(it, packageName, expectedSha256) }

    private fun requireMatchingApk(info: PackageInfo, packageName: String, expectedSha256: String) {
        val sourceDir = info.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }
            ?: throw BootstrapFailure("the device's existing $packageName has no readable base APK")
        if (info.hasSplitApks || apkSha256(File(sourceDir)) != expectedSha256) {
            throw BootstrapFailure("The device already has a different APK for $packageName. Use a deployment " +
                "package that matches the installed APK.")
        }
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
