package app.tekit.daemon.system

import android.content.IIntentReceiver
import android.content.IIntentSender
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageInstallerSession
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.FileInputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The minimum install metadata needed by the session; the protocol rows carry the rest. */
internal data class InstallMetadata(
    val packageName: String,
    val versionCode: Int,
    val size: Long,
)

/**
 * Installs an APK set from file descriptors through one [PackageInstaller] session.
 *
 * The daemon creates and commits the session itself (a session belongs to the UID that created
 * it), streams each descriptor into `base.apk` / `splitN.apk`, waits for the commit result through
 * a local [IIntentSender], and then confirms that PackageManager reports at least the target
 * version. No APK is copied to a path: the descriptors are the only source.
 *
 * The caller owns the descriptors passed to [installFromFds] and closes them after the reply;
 * this class only reads them.
 */
internal class Installer(
    private val packages: Packages,
    private val installer: IPackageInstaller,
) {
    /** Owns an uncommitted Android session until the caller commits or abandons it. */
    class StagedInstall internal constructor(
        internal val id: Int,
        internal val session: PackageInstaller.Session,
    ) {
        fun openBaseApk(): FileInputStream {
            val stream = session.openRead(BASE_APK)
            if (stream is FileInputStream) return stream
            stream.close()
            throw IOException("the install session did not return a file descriptor")
        }
    }

    fun installFromFds(
        fds: List<ParcelFileDescriptor>,
        metadata: InstallMetadata,
        timeoutMs: Long,
        restoreVisibility: Boolean,
        prepareCommit: () -> AutoCloseable,
    ) {
        if (metadata.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        if (metadata.versionCode < 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "version code ${metadata.versionCode} is negative")
        }
        if (metadata.size < 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "install size ${metadata.size} is negative")
        }
        if (timeoutMs <= 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "install timeout $timeoutMs is not positive")
        }
        if (fds.isEmpty()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "no APK descriptors to install")
        }
        val staged = stage(fds, metadata.packageName, metadata.size)
        commit(staged, metadata, timeoutMs, restoreVisibility, prepareCommit)
    }

    fun stageUpdate(fd: ParcelFileDescriptor, maxBytes: Long): StagedInstall =
        stage(listOf(fd), Endpoints.APP_PACKAGE, UNKNOWN_LENGTH, maxBytes, allowDowngrade = false)

    private fun stage(
        fds: List<ParcelFileDescriptor>,
        packageName: String,
        size: Long,
        maxBytes: Long? = null,
        allowDowngrade: Boolean = true,
    ): StagedInstall {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        if (size >= 0) params.setSize(size)
        configureReplacement(params, allowDowngrade)
        val sessionId = step("create an install session for $packageName") {
            installer.createSession(params, Endpoints.PACKAGE_INSTALLER_PACKAGE, Endpoints.USER_ID)
        }
        val session = openCreatedSession(sessionId)
        try {
            fds.forEachIndexed { index, fd ->
                val name = if (index == 0) BASE_APK else "split$index.apk"
                step("write $name into the install session") {
                    writeSession(session, name, fd, maxBytes)
                }
            }
            return StagedInstall(sessionId, session)
        } catch (failure: Throwable) {
            abandon(StagedInstall(sessionId, session), failure)
            throw failure
        }
    }

    fun abandon(staged: StagedInstall, failure: Throwable? = null) {
        try {
            cleanupSession(staged.id, "abandon", failure, staged.session::abandon)
        } finally {
            cleanupSession(staged.id, "close", failure, staged.session::close)
        }
    }

    /** Consumes [staged] even if preparation or commit fails. */
    fun commit(
        staged: StagedInstall,
        metadata: InstallMetadata,
        timeoutMs: Long,
        restoreVisibility: Boolean,
        prepareCommit: () -> AutoCloseable,
        settleFailure: (() -> Unit)? = null,
    ) {
        val sessionId = staged.id
        val session = staged.session
        val receiver = LocalIntentReceiver()
        var protection: AutoCloseable? = null
        var commitAccepted = false
        var abandoned = false
        var installFailure: Throwable? = null
        try {
            step("commit the install of ${metadata.packageName}") {
                val sender = receiver.intentSender()
                protection = prepareCommit()
                session.commit(sender)
            }
            commitAccepted = true
            receiver.awaitSuccess(metadata.packageName, timeoutMs)
            confirmInstalled(metadata.packageName, metadata.versionCode, restoreVisibility)
        } catch (failure: Throwable) {
            installFailure = failure
            if (!commitAccepted || !receiver.isFinished) {
                cleanupSession(sessionId, "abandon", failure) {
                    session.abandon()
                    abandoned = true
                }
            }
            throw failure
        } finally {
            try {
                cleanupSession(sessionId, "close", installFailure, session::close)
            } finally {
                val settle = {
                    protection?.let { restorePersistentApp(metadata.packageName, it) }
                    if (installFailure != null) settleFailure?.invoke()
                    Unit
                }
                if (!commitAccepted || abandoned || receiver.isFinished) {
                    settle()
                } else {
                    // PackageManager can still replace the APK after the caller timed out.
                    receiver.afterFinish(settle)
                }
            }
        }
    }

    fun uninstall(packageName: String) = packages.uninstall(packageName)

    private fun restorePersistentApp(packageName: String, protection: AutoCloseable) {
        try {
            protection.close()
        } catch (failure: Exception) {
            Log.w(TAG, "could not restore the persistent-app entry for $packageName", failure)
        }
    }

    private fun openCreatedSession(sessionId: Int): PackageInstaller.Session = try {
        val raw = step("open install session $sessionId") {
            installer.openSession(sessionId)
        } ?: throw RpcException(ErrorCode.INTERNAL, "install session $sessionId is unavailable")
        step("wrap install session $sessionId") { wrapSession(raw) }
    } catch (failure: Throwable) {
        cleanupSession(sessionId, "abandon", failure) { installer.abandonSession(sessionId) }
        throw failure
    }

    private fun writeSession(
        session: PackageInstaller.Session,
        name: String,
        fd: ParcelFileDescriptor,
        maxBytes: Long?,
    ) {
        val length = fd.statSize.takeIf { it >= 0 } ?: UNKNOWN_LENGTH
        require(maxBytes == null || length <= maxBytes) { "the update APK exceeds $maxBytes bytes" }
        // Read through a duplicate so the caller's descriptor stays open and is closed only by
        // the caller after the reply.
        ParcelFileDescriptor.AutoCloseInputStream(fd.dup()).use { input ->
            session.openWrite(name, 0, length).use { output ->
                if (maxBytes == null) {
                    input.copyTo(output)
                } else {
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= maxBytes) { "the update APK exceeds $maxBytes bytes" }
                        output.write(buffer, 0, count)
                    }
                    // A PFD duplicate carries the data FD. The original carries the sender's status.
                    fd.checkError()
                    require(total > 0) { "the update APK is empty" }
                }
                session.fsync(output)
            }
        }
    }

    private fun wrapSession(raw: IPackageInstallerSession): PackageInstaller.Session =
        PackageInstaller.Session::class.java
            .getDeclaredConstructor(IPackageInstallerSession::class.java)
            .apply { isAccessible = true }
            .newInstance(raw) as PackageInstaller.Session

    /** Same-version replacements are allowed. Managed package rollback can request a downgrade. */
    private fun configureReplacement(params: PackageInstaller.SessionParams, allowDowngrade: Boolean) {
        try {
            val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
            val current = field.getInt(params)
            val flags = current or INSTALL_REPLACE_EXISTING
            field.setInt(params, if (allowDowngrade) flags or INSTALL_ALLOW_DOWNGRADE else flags)
        } catch (failure: ReflectiveOperationException) {
            // PackageManager still decides whether to accept the replacement at commit.
        }
    }

    /** commit's success only means queued; PackageManager must also report the target version. */
    private fun confirmInstalled(packageName: String, targetVersion: Int, restoreVisibility: Boolean) {
        val deadline = System.currentTimeMillis() + CONFIRM_TIMEOUT_MS
        while (true) {
            val installed = try {
                packages.getPackageInfo(packageName).longVersionCode.toInt()
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND && failure.code != ErrorCode.UNAVAILABLE) {
                    throw failure
                }
                -1
            }
            if (installed >= targetVersion) {
                return
            }
            if (restoreVisibility && installed < 0) {
                restoreInstalledVisibility(packageName, targetVersion)
            }
            if (System.currentTimeMillis() >= deadline) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "installed $packageName but PackageManager reports $installed (< $targetVersion)",
                )
            }
            try {
                Thread.sleep(CONFIRM_POLL_MS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RpcException(ErrorCode.TIMEOUT, "interrupted while confirming $packageName")
            }
        }
    }

    /** Exposes a successfully installed APK that PackageManager keeps hidden after replacement. */
    private fun restoreInstalledVisibility(packageName: String, targetVersion: Int) {
        val info = packages.installedPackageInfo(packageName) ?: return
        val app = info.applicationInfo ?: return
        if (app.flags and ApplicationInfo.FLAG_INSTALLED == 0 || info.longVersionCode < targetVersion) return
        packages.setApplicationHiddenIfNeeded(packageName, hidden = false)
    }

    private fun cleanupSession(sessionId: Int, action: String, original: Throwable?, cleanup: () -> Unit) {
        try {
            step("$action install session $sessionId", cleanup)
        } catch (failure: Throwable) {
            if (original != null) {
                if (failure !== original) original.addSuppressed(failure)
            } else if (failure is RpcException) {
                Log.w(TAG, failure.message, failure)
            } else {
                throw failure
            }
        }
    }

    private inline fun <T> step(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw stepFailure(what, failure.targetException ?: failure)
    } catch (failure: SecurityException) {
        throw stepFailure(what, failure)
    } catch (failure: RemoteException) {
        throw stepFailure(what, failure)
    } catch (failure: IOException) {
        throw stepFailure(what, failure)
    } catch (failure: IllegalArgumentException) {
        throw stepFailure(what, failure)
    } catch (failure: ReflectiveOperationException) {
        throw stepFailure(what, failure)
    } catch (failure: LinkageError) {
        throw stepFailure(what, failure)
    } catch (failure: RuntimeException) {
        throw stepFailure(what, failure)
    }

    private fun stepFailure(what: String, failure: Throwable): RpcException {
        if (failure is RpcException) {
            return failure
        }
        val code = when (failure) {
            is SecurityException -> ErrorCode.PERMISSION_DENIED
            is RemoteException -> ErrorCode.UNAVAILABLE
            is IOException -> ErrorCode.IO_ERROR
            is IllegalArgumentException -> ErrorCode.BAD_REQUEST
            else -> ErrorCode.INTERNAL
        }
        return RpcException(code, "could not $what: ${failure.describe()}", failure)
    }

    /**
     * Receives the commit result on a raw binder. A process without an ActivityManager
     * ProcessRecord cannot register a broadcast receiver, so `commit` targets this local sender.
     */
    private class LocalIntentReceiver {
        private val result = CompletableFuture<Intent>()
        private val finished = CompletableFuture<Unit>()
        val isFinished: Boolean get() = finished.isDone

        fun afterFinish(restore: () -> Unit) {
            finished.thenRunAsync { restore() }
        }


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
                val reply = intent ?: Intent()
                if (reply.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE) !=
                    PackageInstaller.STATUS_PENDING_USER_ACTION
                ) {
                    finished.complete(Unit)
                }
                result.complete(reply)
            }
        }

        fun intentSender(): IntentSender =
            IntentSender::class.java
                .getDeclaredConstructor(IIntentSender::class.java)
                .apply { isAccessible = true }
                .newInstance(sender) as IntentSender

        fun awaitSuccess(packageName: String, timeoutMs: Long) {
            val intent = try {
                result.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RpcException(ErrorCode.TIMEOUT, "interrupted while installing $packageName", failure)
            } catch (failure: TimeoutException) {
                throw RpcException(
                    ErrorCode.TIMEOUT,
                    "installing $packageName did not report a result in ${timeoutMs}ms",
                    failure,
                )
            }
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

    private companion object {
        const val TAG = "tekit-daemon-install"
        const val BASE_APK = "base.apk"
        const val UNKNOWN_LENGTH = -1L
        const val CONFIRM_TIMEOUT_MS = 15_000L
        const val CONFIRM_POLL_MS = 500L
        const val INSTALL_REPLACE_EXISTING = 0x00000002
        const val INSTALL_ALLOW_DOWNGRADE = 0x00000080
    }
}
