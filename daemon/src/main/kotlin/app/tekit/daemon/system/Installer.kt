package app.tekit.daemon.system

import android.content.IIntentReceiver
import android.content.IIntentSender
import android.content.Intent
import android.content.IntentSender
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageInstallerSession
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.Closeable
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit

/** The minimum install metadata needed by the session; the protocol rows carry the rest. */
internal data class InstallMetadata(
    val packageName: String,
    val versionCode: Long,
)

/** What one descriptor must deliver: bytes with the lowercase hex [md5], exactly [size] unless 0. */
internal data class ExpectedFile(val size: Long, val md5: String)

private val EXPECTED_MD5 = Regex("[0-9a-f]{32}")

/**
 * The request checks shared by the framework install primitive and the [Installer] session: a
 * non-blank package, a non-negative version, a positive timeout, one file description per
 * descriptor and valid expected file facts. No MDM catalogue row and no package restriction is
 * checked here.
 */
internal fun requireInstallRequest(
    metadata: InstallMetadata,
    expected: List<ExpectedFile>,
    fileCount: Int,
    timeoutMs: Long,
) {
    if (metadata.packageName.isBlank()) {
        throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
    }
    if (metadata.versionCode < 0L) {
        throw RpcException(ErrorCode.BAD_REQUEST, "version code ${metadata.versionCode} is negative")
    }
    if (timeoutMs <= 0) {
        throw RpcException(ErrorCode.BAD_REQUEST, "install timeout $timeoutMs is not positive")
    }
    if (fileCount <= 0) {
        throw RpcException(ErrorCode.BAD_REQUEST, "no APK descriptors to install")
    }
    if (expected.size != fileCount) {
        throw RpcException(
            ErrorCode.BAD_REQUEST,
            "$fileCount APK descriptors but ${expected.size} file descriptions",
        )
    }
    expected.forEach { file ->
        if (file.size < 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "APK size ${file.size} is negative")
        }
        if (!EXPECTED_MD5.matches(file.md5)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "md5 ${file.md5} is not 32 lowercase hex characters",
            )
        }
    }
}

/**
 * Installs an APK set from file descriptors through one [PackageInstaller] session.
 *
 * The daemon creates and commits the session itself (a session belongs to the UID that created
 * it), streams each descriptor into `base.apk` / `splitN.apk`, waits for the commit result through
 * a local [IIntentSender], and then confirms that PackageManager reports at least the target
 * version. No APK is copied to a path: the descriptors are the only source.
 *
 * A descriptor may be a file or a pipe. The session is committed only when every descriptor
 * delivered exactly its [ExpectedFile] bytes and a reliable pipe's writer closed without an error;
 * otherwise the session is abandoned, so a stream that broke or changed is never installed.
 *
 * The caller owns the descriptors passed to [installFromFds] and closes them after the reply;
 * this class only reads them.
 */
internal class Installer(
    private val packages: Packages,
    private val installer: IPackageInstaller,
    private val userId: Int,
) {
    /** [beforeCommit] runs after staging succeeds. A failure there abandons the unsubmitted session. */
    fun installFromFds(
        fds: List<ParcelFileDescriptor>,
        expected: List<ExpectedFile>,
        metadata: InstallMetadata,
        timeoutMs: Long,
        beforeCommit: () -> Unit = {},
    ) {
        requireInstallRequest(metadata, expected, fds.size, timeoutMs)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(metadata.packageName)
        params.setSize(expected.sumOf { it.size })
        allowReplaceAndDowngrade(params)
        val receiver = LocalIntentReceiver()
        val sessionId = step("create an install session for ${metadata.packageName}") {
            installer.createSession(params, Endpoints.PACKAGE_INSTALLER_PACKAGE, userId)
        }
        val commitAction = "commit the install of ${metadata.packageName}"
        submitInstallSession(
            open = { openSession(sessionId) },
            abandon = { installer.abandonSession(sessionId) },
            prepare = { session ->
                fds.forEachIndexed { index, fd ->
                    val name = if (index == 0) BASE_APK else "split$index.apk"
                    step("write $name into the install session") {
                        writeSession(session, name, fd, expected[index])
                    }
                }
                val sender = step(commitAction) { receiver.intentSender() }
                beforeCommit()
                sender
            },
            commit = { session, sender ->
                try {
                    step(commitAction) { session.commit(sender) }
                } catch (failure: RpcException) {
                    if (failure.cause is RemoteException) {
                        throw RpcException(ErrorCode.DISCONNECTED, failure.message.orEmpty(), failure.cause)
                    }
                    throw failure
                }
            },
        )
        receiver.awaitSuccess(metadata.packageName, timeoutMs)
        confirmInstalled(metadata.packageName, metadata.versionCode)
    }

    fun uninstall(packageName: String) = packages.uninstall(packageName)

    private fun openSession(sessionId: Int): PackageInstaller.Session {
        val raw = step("open install session $sessionId") {
            installer.openSession(sessionId)
        } ?: throw RpcException(ErrorCode.INTERNAL, "install session $sessionId is unavailable")
        return try {
            step("wrap install session $sessionId") { wrapSession(raw) }
        } catch (failure: Throwable) {
            runCatching { raw.close() }.exceptionOrNull()?.let { failure.addSuppressed(it) }
            throw failure
        }
    }

    private fun writeSession(
        session: PackageInstaller.Session,
        name: String,
        fd: ParcelFileDescriptor,
        expected: ExpectedFile,
    ) {
        val digest = MessageDigest.getInstance("MD5")
        var total = 0L
        // Read through a duplicate so the caller's descriptor stays open and is closed only by
        // the caller after the reply.
        ParcelFileDescriptor.AutoCloseInputStream(fd.dup()).use { input ->
            session.openWrite(name, 0, expected.size.takeIf { it > 0 } ?: UNKNOWN_LENGTH).use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (expected.size > 0 && total > expected.size) {
                        throw RpcException(
                            ErrorCode.BAD_REQUEST,
                            "$name is longer than the announced ${expected.size} bytes",
                        )
                    }
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
                // A reliable pipe reports here whether its writer finished or gave up.
                fd.checkError()
                if (expected.size > 0 && total != expected.size) {
                    throw RpcException(
                        ErrorCode.BAD_REQUEST,
                        "$name ended after $total of ${expected.size} bytes",
                    )
                }
                val md5 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (md5 != expected.md5) {
                    throw RpcException(
                        ErrorCode.BAD_REQUEST,
                        "$name has md5 $md5, expected ${expected.md5}",
                    )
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

    /** Lets a same-version overwrite and a rollback reinstall an earlier version. */
    private fun allowReplaceAndDowngrade(params: PackageInstaller.SessionParams) {
        try {
            val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
            val current = field.getInt(params)
            field.setInt(params, current or INSTALL_REPLACE_EXISTING or INSTALL_ALLOW_DOWNGRADE)
        } catch (failure: ReflectiveOperationException) {
            // The install proceeds; a refused same-version or downgrade surfaces at commit.
        }
    }

    /** commit's success only means queued; PackageManager must also report the target version. */
    private fun confirmInstalled(packageName: String, targetVersion: Long) {
        val deadline = System.currentTimeMillis() + CONFIRM_TIMEOUT_MS
        while (true) {
            val installed = try {
                packages.versionCode(packageName)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND && failure.code != ErrorCode.UNAVAILABLE) {
                    throw failure
                }
                -1L
            }
            if (installed >= targetVersion) {
                return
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

        fun intentSender(): IntentSender =
            IntentSender::class.java
                .getDeclaredConstructor(IIntentSender::class.java)
                .apply { isAccessible = true }
                .newInstance(sender) as IntentSender

        fun awaitSuccess(packageName: String, timeoutMs: Long) {
            val intent = try {
                results.poll(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RpcException(ErrorCode.TIMEOUT, "interrupted while installing $packageName")
            } ?: throw RpcException(
                ErrorCode.TIMEOUT,
                "installing $packageName did not report a result in ${timeoutMs}ms",
            )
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
        const val BASE_APK = "base.apk"
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val UNKNOWN_LENGTH = -1L
        const val OFFER_TIMEOUT_SECONDS = 5L
        const val CONFIRM_TIMEOUT_MS = 15_000L
        const val CONFIRM_POLL_MS = 500L
        const val INSTALL_REPLACE_EXISTING = 0x00000002
        const val INSTALL_ALLOW_DOWNGRADE = 0x00000080
    }
}

/** Releases the client handle and abandons only sessions that have not been submitted. */
internal inline fun <Session : Closeable, Prepared> submitInstallSession(
    open: () -> Session,
    abandon: () -> Unit,
    prepare: (Session) -> Prepared,
    commit: (Session, Prepared) -> Unit,
): Prepared {
    var session: Session? = null
    var commitAttempted = false
    var primaryFailure: Throwable? = null
    try {
        val opened = open()
        session = opened
        val prepared = prepare(opened)
        commitAttempted = true
        commit(opened, prepared)
        return prepared
    } catch (failure: Throwable) {
        primaryFailure = failure
        val cause = if (failure is RpcException) failure.cause else failure
        // Permission and argument rejections are synchronous. A transport failure can follow dispatch.
        if (!commitAttempted || cause is SecurityException || cause is IllegalArgumentException) {
            runCatching(abandon).exceptionOrNull()?.let { failure.addSuppressed(it) }
        }
        throw failure
    } finally {
        // Closing a client handle does not change the commit result.
        val closeFailure = runCatching { session?.close() }.exceptionOrNull()
        if (closeFailure != null) primaryFailure?.addSuppressed(closeFailure)
    }
}
