package app.tekit.primary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import app.tekit.InstallStatusReceiver
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val PROFILE_INSTALL_CALLBACK_TIMEOUT_MS = 300_000L

/** A verified package installation with optional launch information and an OBB write failure. */
internal data class ProfileInstallResult(val launch: Intent?, val expansionFailure: Exception?)

internal enum class ProfileInstallFailure {
    APPS_RESTRICTED,
    SOURCE_RESTRICTED_GLOBALLY,
    SOURCE_RESTRICTED,
    SOURCE_ACCESS_MISSING,
    SOURCE_CHANGED,
    CANCELLED,
    BLOCKED,
    SYSTEM_FAILURE,
}

internal class ProfileInstallException(
    val reason: ProfileInstallFailure,
    val detail: String? = null,
) : IOException(detail)

internal class ProfileInstallUnconfirmedException(cause: Exception? = null) : IOException(cause)

internal data class InstalledProfilePackage(
    val packageName: String?,
    val longVersionCode: Long,
    val splitNames: List<String>?,
)

internal object ProfileInstall {
    suspend fun install(
        context: Context,
        prepared: PreparedInstall,
        selected: Set<String>,
        confirm: suspend (Intent) -> Unit,
    ): ProfileInstallResult {
        val packageManager = context.packageManager
        val base = prepared.base
        val splitNames = prepared.plan.splits.map { it.name }.intersect(selected)
        submitAndAwaitSuccess(context, packageManager, base.packageName, prepared.files(splitNames), confirm)
        return completeProfileInstall(context, prepared, splitNames)
    }

    /**
     * Verifies the package and selected splits in Primary's own package service, writes the
     * expansion files and resolves the optional Open action. Both installation paths use this
     * after the session or Daemon has reported success.
     */
    internal suspend fun completeProfileInstall(
        context: Context,
        prepared: PreparedInstall,
        splitNames: Set<String>,
    ): ProfileInstallResult {
        val packageManager = context.packageManager
        val base = prepared.base
        coroutineContext.ensureActive()
        base.confirmProfileInstall(splitNames) {
            val installed = packageManager.getPackageInfo(base.packageName, 0)
            InstalledProfilePackage(
                installed.packageName,
                installed.longVersionCode,
                installed.splitNames?.asList(),
            )
        }
        coroutineContext.ensureActive()
        val expansionFailure = try {
            prepared.writeExpansions()
            null
        } catch (failure: IOException) {
            failure
        } catch (failure: SecurityException) {
            failure
        }
        coroutineContext.ensureActive()
        val launch = try {
            packageManager.getLaunchIntentForPackage(base.packageName)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: RuntimeException) {
            // The installation is verified. Only the optional Open action is unavailable.
            null
        }
        return ProfileInstallResult(launch, expansionFailure)
    }

    private suspend fun submitAndAwaitSuccess(
        context: Context,
        packageManager: PackageManager,
        packageName: String,
        apks: List<StreamedFile>,
        confirm: suspend (Intent) -> Unit,
    ) {
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            setSize(apks.sumOf { it.size })
        }
        val sessionId = installer.createSession(params)
        var commitAttempted = false
        try {
            InstallStatusReceiver.awaitResult(context) { sender, results ->
                installer.openSession(sessionId).use { session ->
                    apks.forEachIndexed { index, apk ->
                        coroutineContext.ensureActive()
                        val name = if (index == 0) "base.apk" else "split_$index.apk"
                        session.openWrite(name, 0, apk.size).use { output ->
                            val digest = MessageDigest.getInstance("MD5")
                            apk.writeTo(DigestOutputStream(output, digest))
                            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            if (actual != apk.md5) throw ProfileInstallException(ProfileInstallFailure.SOURCE_CHANGED)
                            session.fsync(output)
                        }
                    }
                    coroutineContext.ensureActive()
                    commitAttempted = true
                    session.commit(sender)
                }
                results.awaitInstallSuccess(context, packageManager, sessionId, packageName, confirm)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            if (!commitAttempted) throw failure
            throw ProfileInstallUnconfirmedException(failure)
        } finally {
            try {
                installer.abandonSession(sessionId)
            } catch (_: RuntimeException) {
                // Android may already have closed the session after a terminal result.
            }
        }
    }

    private suspend fun ReceiveChannel<Intent>.awaitInstallSuccess(
        context: Context,
        packageManager: PackageManager,
        sessionId: Int,
        packageName: String,
        confirm: suspend (Intent) -> Unit,
    ) {
        while (true) {
            val result = awaitProfileInstallCallback()
            result.checkReportedIdentity(sessionId, packageName)
            val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION ||
                status == PackageInstaller.STATUS_FAILURE_BLOCKED
            ) {
                val users = context.getSystemService(UserManager::class.java)
                val sourceFailure = profileInstallSourceFailure(
                    hasRestriction = { users?.hasUserRestriction(it) == true },
                    canRequest = packageManager::canRequestPackageInstalls,
                )
                if (sourceFailure != null) throw ProfileInstallException(sourceFailure)
            }
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirmation = result.confirmationIntent()
                        ?: throw ProfileInstallUnconfirmedException()
                    confirmation.checkReportedIdentity(sessionId, packageName)
                    // Start the next callback deadline after the UI launches Android's prompt.
                    confirm(confirmation)
                }
                PackageInstaller.STATUS_SUCCESS -> return
                else -> throw ProfileInstallException(
                    profileInstallFailure(status),
                    result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.checkReportedIdentity(sessionId: Int, packageName: String) {
        val reported = extras
        requireProfileInstallIdentity(
            sessionId,
            packageName,
            reported?.get(PackageInstaller.EXTRA_SESSION_ID),
            reported?.get(PackageInstaller.EXTRA_PACKAGE_NAME),
        )
    }

    private fun Intent.confirmationIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(Intent.EXTRA_INTENT)
        }
}

internal suspend fun <T : Any> ReceiveChannel<T>.awaitProfileInstallCallback(
    timeoutMs: Long = PROFILE_INSTALL_CALLBACK_TIMEOUT_MS,
): T = withTimeoutOrNull(timeoutMs) { receive() } ?: throw ProfileInstallUnconfirmedException()

internal fun requireProfileInstallIdentity(
    sessionId: Int,
    packageName: String,
    reportedSessionId: Any?,
    reportedPackageName: Any?,
) {
    // The private callback is created for this submission. Android may omit identity extras.
    if ((reportedSessionId != null && reportedSessionId != sessionId) ||
        (reportedPackageName != null && reportedPackageName != packageName)
    ) {
        throw ProfileInstallUnconfirmedException()
    }
}

internal fun LocalApk.confirmProfileInstall(
    splitNames: Set<String>,
    readInstalled: () -> InstalledProfilePackage,
) {
    val (installedPackage, installedVersion, installedSplits) = try {
        readInstalled()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: PackageManager.NameNotFoundException) {
        throw ProfileInstallUnconfirmedException(failure)
    } catch (failure: RuntimeException) {
        throw ProfileInstallUnconfirmedException(failure)
    }
    if (installedPackage != packageName || installedVersion != longVersionCode ||
        installedSplits.orEmpty().toSet() != splitNames
    ) {
        throw ProfileInstallUnconfirmedException()
    }
}

internal fun profileInstallSourceFailure(
    hasRestriction: (String) -> Boolean,
    canRequest: () -> Boolean,
    sdk: Int = Build.VERSION.SDK_INT,
): ProfileInstallFailure? = when {
    hasRestriction(UserManager.DISALLOW_INSTALL_APPS) -> ProfileInstallFailure.APPS_RESTRICTED
    sdk >= Build.VERSION_CODES.Q && hasRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY) ->
        ProfileInstallFailure.SOURCE_RESTRICTED_GLOBALLY
    hasRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) -> ProfileInstallFailure.SOURCE_RESTRICTED
    !canRequest() -> ProfileInstallFailure.SOURCE_ACCESS_MISSING
    else -> null
}

internal fun profileInstallFailure(status: Int): ProfileInstallFailure = when (status) {
    PackageInstaller.STATUS_FAILURE_ABORTED -> ProfileInstallFailure.CANCELLED
    PackageInstaller.STATUS_FAILURE_BLOCKED -> ProfileInstallFailure.BLOCKED
    PackageInstaller.STATUS_FAILURE,
    PackageInstaller.STATUS_FAILURE_INVALID,
    PackageInstaller.STATUS_FAILURE_CONFLICT,
    PackageInstaller.STATUS_FAILURE_STORAGE,
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
    PackageInstaller.STATUS_FAILURE_TIMEOUT -> ProfileInstallFailure.SYSTEM_FAILURE
    else -> throw ProfileInstallUnconfirmedException()
}
