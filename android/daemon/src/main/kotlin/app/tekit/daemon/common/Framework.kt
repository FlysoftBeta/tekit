package app.tekit.daemon.common

import android.content.IIntentReceiver
import android.content.IIntentSender
import android.content.Intent
import android.content.IntentSender
import android.content.pm.IPackageDeleteObserver2
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageInstallerSession
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal data class InstalledPackage(val versionCode: Int, val lastUpdateTime: Long)

/** Calls into system services through hidden binder interfaces, mapping their failures once. */
internal object Framework {
    fun packageUid(packageName: String, userId: Int): Int {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = packageManager()
        val uid = binderCall("look up $packageName") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageUid(packageName, 0L, userId)
            } else {
                manager.getPackageUid(packageName, 0, userId)
            }
        }
        if (uid == -1) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return uid
    }

    fun versionCode(packageName: String, userId: Int): Int {
        return packageInfo(packageName, userId).longVersionCode.toInt()
    }

    /** The installed versionCode and the time of its last install, which a same-version reinstall also moves. */
    fun installedPackage(packageName: String, userId: Int): InstalledPackage {
        val info = packageInfo(packageName, userId)
        return InstalledPackage(info.longVersionCode.toInt(), info.lastUpdateTime)
    }

    /**
     * Deletes a package through PackageManager; the system UID owns DELETE_PACKAGES.
     * `VERSION_CODE_HIGHEST` removes whichever version is installed.
     */
    fun uninstall(packageName: String, userId: Int) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val returnCode = AtomicInteger(PENDING)
        val latch = CountDownLatch(1)
        val observer = object : IPackageDeleteObserver2.Stub() {
            override fun onUserActionRequired(intent: Intent) {
                returnCode.compareAndSet(PENDING, AWAITING_USER)
                latch.countDown()
            }

            override fun onPackageDeleted(name: String?, code: Int, message: String?) {
                returnCode.set(code)
                latch.countDown()
            }
        }
        binderCall("uninstall $packageName") {
            packageManager().deletePackageVersioned(
                VersionedPackage(packageName, PackageManager.VERSION_CODE_HIGHEST),
                observer,
                userId,
                0,
            )
        }
        val finished = try {
            latch.await(UNINSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            throw RpcException(ErrorCode.TIMEOUT, "uninstalling $packageName timed out")
        }
        when (returnCode.get()) {
            DELETE_SUCCEEDED -> Unit
            AWAITING_USER -> throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "the system requires user confirmation to uninstall $packageName",
            )
            else -> throw RpcException(
                ErrorCode.INTERNAL,
                "PackageManager refused to uninstall $packageName (${returnCode.get()})",
            )
        }
    }

    /**
     * Installs [apkPath] through a PackageInstaller session committed as [installerPackage]. The
     * system UID owns INSTALL_PACKAGES; the OEM framework lets the install run without a user prompt
     * when the target package is in the install whitelist and the installer is the one it trusts.
     * The APK is handed to the session as an open read-only fd, so no public copy is needed. The
     * commit result is read back through a local binder [LocalIntentReceiver] (teksystemd has no
     * ActivityManager ProcessRecord to receive a broadcast), then confirmed against PackageManager.
     */
    fun sessionInstall(
        apkPath: String,
        packageName: String,
        targetVersion: Int,
        installerPackage: String,
        userId: Int,
        timeoutMillis: Long,
    ) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val apk = File(apkPath)
        if (!apk.isFile) {
            throw RpcException(ErrorCode.IO_ERROR, "no APK to install at $apkPath")
        }
        val installer = binderCall("open the package installer") { packageManager().getPackageInstaller() }
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package installer is unavailable")
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(apk.length())
        allowReplaceAndDowngrade(params)
        val sessionId = binderCall("create an install session for $packageName") {
            installer.createSession(params, installerPackage, userId)
        }
        val session = binderCall("open install session $sessionId") { installer.openSession(sessionId) }
            ?: throw RpcException(ErrorCode.INTERNAL, "install session $sessionId is unavailable")
        val receiver = LocalIntentReceiver()
        try {
            writeSession(session, apk)
            binderCall("commit the install of $packageName") {
                session.commit(receiver.intentSender(), false)
            }
        } catch (failure: RpcException) {
            abandonQuietly(session)
            throw failure
        }
        receiver.awaitSuccess(packageName, timeoutMillis)
        confirmInstalled(packageName, targetVersion, userId)
    }

    private fun writeSession(session: IPackageInstallerSession, apk: File) {
        val fd = try {
            ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not open $apk: ${failure.message}", failure)
        }
        fd.use {
            binderCall("write the APK into the install session") {
                session.write("base.apk", 0, apk.length(), it)
            }
        }
    }

    /** Lets a same-version write overwrite and a rollback reinstall an earlier version. */
    private fun allowReplaceAndDowngrade(params: PackageInstaller.SessionParams) {
        try {
            val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
            val current = field.getInt(params)
            field.setInt(params, current or INSTALL_REPLACE_EXISTING or INSTALL_ALLOW_DOWNGRADE)
        } catch (failure: ReflectiveOperationException) {
            // The install still proceeds; a refused same-version or downgrade surfaces at commit.
        }
    }

    private fun confirmInstalled(packageName: String, targetVersion: Int, userId: Int) {
        val deadline = System.currentTimeMillis() + CONFIRM_TIMEOUT_MILLIS
        while (true) {
            val version = try {
                versionCode(packageName, userId)
            } catch (failure: RpcException) {
                -1
            }
            if (version >= targetVersion) {
                return
            }
            if (System.currentTimeMillis() >= deadline) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "installed $packageName but PackageManager still reports $version (< $targetVersion)",
                )
            }
            try {
                Thread.sleep(CONFIRM_POLL_MILLIS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun abandonQuietly(session: IPackageInstallerSession) {
        try {
            session.abandon()
        } catch (failure: RemoteException) {
            // The session service may already be gone; there is nothing local to release.
        } catch (failure: RuntimeException) {
            // Same as above.
        }
    }

    /**
     * Receives a PackageInstaller commit result on a raw binder, without an ActivityManager
     * ProcessRecord. The [send] signature is the device's API 28 one, so the class is concrete at
     * runtime; the commit result Intent is handed off through a [SynchronousQueue].
     */
    private class LocalIntentReceiver {
        private val results = SynchronousQueue<Intent>()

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
                try {
                    results.offer(intent ?: Intent(), OFFER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        fun intentSender(): IntentSender {
            val constructor = IntentSender::class.java.getDeclaredConstructor(IIntentSender::class.java)
            constructor.isAccessible = true
            return constructor.newInstance(sender) as IntentSender
        }

        fun awaitSuccess(packageName: String, timeoutMillis: Long) {
            val intent = try {
                results.poll(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RpcException(ErrorCode.TIMEOUT, "interrupted while installing $packageName")
            } ?: throw RpcException(ErrorCode.TIMEOUT, "installing $packageName did not report a result in time")
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_SUCCESS -> Unit
                PackageInstaller.STATUS_PENDING_USER_ACTION -> throw RpcException(
                    ErrorCode.PERMISSION_DENIED,
                    "the silent install of $packageName needs user action; " +
                        "check ${Endpoints.INSTALL_WHITELIST_KEY} and the installer",
                )
                else -> throw RpcException(
                    ErrorCode.INTERNAL,
                    "PackageManager refused to install $packageName (status $status): " +
                        (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "no message"),
                )
            }
        }
    }

    private fun packageInfo(packageName: String, userId: Int): PackageInfo {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = packageManager()
        val info = binderCall("look up $packageName") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(packageName, 0L, userId)
            } else {
                manager.getPackageInfo(packageName, 0, userId)
            }
        }
        if (info == null) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return info
    }

    /** A dead system service is UNAVAILABLE; a refused call is PERMISSION_DENIED. */
    private inline fun <T> binderCall(what: String, call: () -> T): T = try {
        call()
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "could not $what: ${failure.message}", failure)
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, "could not $what", failure)
    }

    private fun packageManager(): IPackageManager =
        IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw RpcException(ErrorCode.INTERNAL, "package manager is unavailable")

    private const val UNINSTALL_TIMEOUT_SECONDS = 60L
    private const val DELETE_SUCCEEDED = 1

    /** `PackageManager.INSTALL_REPLACE_EXISTING` / `INSTALL_ALLOW_DOWNGRADE` (hidden constants). */
    private const val INSTALL_REPLACE_EXISTING = 0x00000002
    private const val INSTALL_ALLOW_DOWNGRADE = 0x00000080
    private const val CONFIRM_TIMEOUT_MILLIS = 15_000L
    private const val CONFIRM_POLL_MILLIS = 500L
    private const val OFFER_TIMEOUT_SECONDS = 5L

    /** Placeholders the observer uses before PackageManager reports a real delete return code. */
    private const val PENDING = Int.MIN_VALUE
    private const val AWAITING_USER = Int.MIN_VALUE + 1
}
