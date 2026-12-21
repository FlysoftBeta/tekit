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

internal object ProfileInstall {
    suspend fun install(
        context: Context,
        prepared: PreparedInstall,
        selected: Set<String>,
        confirm: suspend (Intent) -> Unit,
    ): ProfileInstallResult {
        val packageManager = context.packageManager
        val installer = packageManager.packageInstaller
        val apks = prepared.files(selected)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(prepared.base.packageName)
            setSize(apks.sumOf { it.size })
        }
        val id = installer.createSession(params)
        var commitAttempted = false
        try {
            InstallStatusReceiver.awaitResult(context) { sender, results ->
                installer.openSession(id).use { session ->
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
                while (true) {
                    val result = results.awaitProfileInstallCallback()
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
                            // Start the next callback deadline after the UI launches Android's prompt.
                            confirm(confirmation)
                        }
                        PackageInstaller.STATUS_SUCCESS -> break
                        else -> throw ProfileInstallException(
                            profileInstallFailure(status),
                            result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                        )
                    }
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            if (!commitAttempted) throw failure
            throw ProfileInstallUnconfirmedException(failure)
        } finally {
            try {
                installer.abandonSession(id)
            } catch (_: RuntimeException) {
                // Android may already have closed the session after a terminal result.
            }
        }
        prepared.base.confirmProfileInstall {
            val installed = packageManager.getPackageInfo(prepared.base.packageName, 0)
            installed.packageName to installed.longVersionCode
        }
        val expansionFailure = try {
            prepared.writeExpansions()
            null
        } catch (failure: IOException) {
            failure
        } catch (failure: SecurityException) {
            failure
        }
        val launch = try {
            packageManager.getLaunchIntentForPackage(prepared.base.packageName)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: RuntimeException) {
            // The package and version were verified. Only the optional Open action is unavailable.
            null
        }
        return ProfileInstallResult(launch, expansionFailure)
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

internal fun LocalApk.confirmProfileInstall(readInstalled: () -> Pair<String?, Long>) {
    val (installedPackage, installedVersion) = try {
        readInstalled()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: PackageManager.NameNotFoundException) {
        throw ProfileInstallUnconfirmedException(failure)
    } catch (failure: RuntimeException) {
        throw ProfileInstallUnconfirmedException(failure)
    }
    if (installedPackage != packageName || installedVersion != longVersionCode) {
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
