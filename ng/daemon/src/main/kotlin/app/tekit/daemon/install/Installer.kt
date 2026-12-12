package app.tekit.daemon.install

import android.content.Intent
import android.content.IntentSender
import android.content.pm.IPackageDeleteObserver2
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageInstallerSession
import android.content.pm.IPackageManager
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit

/**
 * Installs and removes packages as uid 1000. The PackageInstaller binder is supplied by the App:
 * app_process in the engineering-mode domain cannot find package_service through ServiceManager.
 */
internal class Installer(
    private val packageManager: IPackageManager,
    private val packageInstaller: IPackageInstaller,
) {
    fun install(
        apks: List<File>,
        packageName: String,
        targetVersion: Int,
        timeoutMs: Long,
    ) {
        require(apks.isNotEmpty()) { "no APK to install for $packageName" }
        apks.firstOrNull { !it.isFile }?.let { throw IllegalArgumentException("no APK at ${it.path}") }

        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            setSize(apks.sumOf { it.length() })
        }
        allowReplaceAndDowngrade(params)
        val sessionId = packageInstaller.createSession(params, INSTALLER_PACKAGE, USER_ID)
        val raw = packageInstaller.openSession(sessionId)
            ?: throw IllegalStateException("install session $sessionId is unavailable")
        val session = wrapSession(raw)
        val receiver = LocalIntentReceiver()
        try {
            apks.forEachIndexed { index, apk ->
                val name = if (index == 0) "base.apk" else "split$index.apk"
                session.openWrite(name, 0, apk.length()).use { output ->
                    apk.inputStream().use { input -> input.copyTo(output) }
                    session.fsync(output)
                }
            }
            session.commit(receiver.intentSender())
        } catch (failure: Exception) {
            runCatching { session.abandon() }
            throw failure
        }
        receiver.awaitSuccess(packageName, timeoutMs)
        confirmInstalled(packageName, targetVersion)
        Log.i(TAG, "installed $packageName $targetVersion from ${apks.map { it.path }}")
    }

    /** Streams one APK from a file descriptor, used by the App's update picker. */
    fun installFromFd(
        apk: ParcelFileDescriptor,
        packageName: String,
        targetVersion: Int,
        timeoutMs: Long,
    ) {
        val size = apk.statSize.coerceAtLeast(0L)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            setSize(size)
        }
        allowReplaceAndDowngrade(params)
        val sessionId = packageInstaller.createSession(params, INSTALLER_PACKAGE, USER_ID)
        val raw = packageInstaller.openSession(sessionId)
            ?: throw IllegalStateException("install session $sessionId is unavailable")
        val session = wrapSession(raw)
        val receiver = LocalIntentReceiver()
        try {
            session.openWrite("base.apk", 0, size).use { output ->
                FileInputStream(apk.fileDescriptor).use { input -> input.copyTo(output) }
                session.fsync(output)
            }
            session.commit(receiver.intentSender())
        } catch (failure: Exception) {
            runCatching { session.abandon() }
            throw failure
        }
        receiver.awaitSuccess(packageName, timeoutMs)
        confirmInstalled(packageName, targetVersion)
        Log.i(TAG, "installed $packageName $targetVersion from a file descriptor")
    }

    fun uninstall(packageName: String, timeoutMs: Long = 60_000L) {
        val result = CountDownLatch(1)
        val code = intArrayOf(Int.MIN_VALUE)
        val observer = object : IPackageDeleteObserver2.Stub() {
            override fun onUserActionRequired(intent: Intent) {
                code[0] = USER_ACTION_REQUIRED
                result.countDown()
            }

            override fun onPackageDeleted(name: String?, returnCode: Int, message: String?) {
                code[0] = returnCode
                result.countDown()
            }
        }
        packageManager.deletePackageVersioned(
            VersionedPackage(packageName, PackageManager.VERSION_CODE_HIGHEST),
            observer,
            USER_ID,
            0,
        )
        if (!result.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("uninstall $packageName timed out")
        }
        when (code[0]) {
            DELETE_SUCCEEDED -> Unit
            USER_ACTION_REQUIRED -> throw SecurityException("uninstall $packageName needs user action")
            else -> throw IllegalStateException("PackageManager refused to uninstall $packageName (${code[0]})")
        }
    }

    private fun confirmInstalled(packageName: String, expected: Int) {
        val deadline = System.currentTimeMillis() + CONFIRM_TIMEOUT_MS
        while (true) {
            val installed = runCatching {
                packageManager.getPackageInfo(packageName, 0, USER_ID)?.versionCode ?: -1
            }.getOrDefault(-1)
            if (installed >= expected) return
            if (System.currentTimeMillis() >= deadline) {
                throw IllegalStateException(
                    "installed $packageName but PackageManager reports $installed (< $expected)",
                )
            }
            Thread.sleep(250L)
        }
    }

    private fun allowReplaceAndDowngrade(params: PackageInstaller.SessionParams) {
        runCatching {
            val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
            field.setInt(params, field.getInt(params) or INSTALL_REPLACE_EXISTING or INSTALL_ALLOW_DOWNGRADE)
        }
    }

    private fun wrapSession(raw: IPackageInstallerSession): PackageInstaller.Session {
        val constructor = PackageInstaller.Session::class.java
            .getDeclaredConstructor(IPackageInstallerSession::class.java)
        constructor.isAccessible = true
        return constructor.newInstance(raw) as PackageInstaller.Session
    }

    private class LocalIntentReceiver {
        private val results = SynchronousQueue<Intent>()

        private val sender = object : android.content.IIntentSender.Stub() {
            override fun send(
                code: Int,
                intent: Intent?,
                resolvedType: String?,
                whitelistToken: IBinder?,
                finishedReceiver: android.content.IIntentReceiver?,
                requiredPermission: String?,
                options: Bundle?,
            ) {
                results.offer(intent ?: Intent(), 5, TimeUnit.SECONDS)
            }
        }

        fun intentSender(): IntentSender {
            val constructor = IntentSender::class.java
                .getDeclaredConstructor(android.content.IIntentSender::class.java)
            constructor.isAccessible = true
            return constructor.newInstance(sender) as IntentSender
        }

        fun awaitSuccess(packageName: String, timeoutMs: Long) {
            val intent = results.poll(timeoutMs, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("installing $packageName did not report a result")
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_SUCCESS -> Unit
                PackageInstaller.STATUS_PENDING_USER_ACTION -> throw SecurityException(
                    "silent install of $packageName needs user action; check install_whitelist and installer",
                )
                else -> throw IllegalStateException(
                    "refused $packageName (status $status): " +
                        (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "no message"),
                )
            }
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-install"
        const val INSTALLER_PACKAGE = "com.android.packageinstaller"
        const val USER_ID = 0
        const val INSTALL_REPLACE_EXISTING = 0x00000002
        const val INSTALL_ALLOW_DOWNGRADE = 0x00000080
        const val USER_ACTION_REQUIRED = Int.MIN_VALUE + 1
        const val DELETE_SUCCEEDED = 1
        const val CONFIRM_TIMEOUT_MS = 15_000L
    }
}
