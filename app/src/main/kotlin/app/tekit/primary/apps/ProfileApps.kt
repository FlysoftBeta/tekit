package app.tekit.primary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import app.tekit.InstallStatusReceiver
import app.tekit.R
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val PROFILE_INSTALL_CALLBACK_TIMEOUT_MS = 300_000L

internal data class ProfileApp(
    val packageName: String,
    val label: String,
    val version: String,
    val launch: Intent?,
)

internal object ProfileApps {
    fun list(context: Context): List<ProfileApp> = with(context.packageManager) {
        getInstalledPackages(0).mapNotNull { info ->
            val app = info.applicationInfo ?: return@mapNotNull null
            if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0 || info.packageName == context.packageName) {
                return@mapNotNull null
            }
            ProfileApp(
                packageName = info.packageName,
                label = getApplicationLabel(app).toString(),
                version = info.versionName ?: info.longVersionCode.toString(),
                launch = getLaunchIntentForPackage(info.packageName),
            )
        }.sortedWith(compareBy<ProfileApp> { it.label.lowercase() }.thenBy { it.packageName })
    }

    @Suppress("DEPRECATION")
    fun uninstallIntent(packageName: String): Intent =
        Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", packageName, null))
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)

    suspend fun install(
        context: Context,
        prepared: PreparedInstall,
        selected: Set<String>,
        confirm: suspend (Intent) -> Unit,
    ): String? {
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
            InstallStatusReceiver.awaitResult(context) { status, results ->
                installer.openSession(id).use { session ->
                    apks.forEachIndexed { index, apk ->
                        coroutineContext.ensureActive()
                        val name = if (index == 0) "base.apk" else "split_$index.apk"
                        session.openWrite(name, 0, apk.size).use { output ->
                            val digest = MessageDigest.getInstance("MD5")
                            apk.writeTo(DigestOutputStream(output, digest))
                            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            if (actual != apk.md5) {
                                throw InstallPackageException(context.getString(R.string.install_source_changed))
                            }
                            session.fsync(output)
                        }
                    }
                    coroutineContext.ensureActive()
                    commitAttempted = true
                    session.commit(status)
                }
                while (true) {
                    val result = results.awaitProfileInstallCallback()
                    val outcome = profileInstallOutcome(result.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE))
                    if (outcome == ProfileInstallOutcome.CONFIRM || outcome == ProfileInstallOutcome.BLOCKED) {
                        val users = context.getSystemService(UserManager::class.java)
                        val sourceFailure = profileInstallSourceFailure(
                            hasRestriction = { users?.hasUserRestriction(it) == true },
                            canRequest = packageManager::canRequestPackageInstalls,
                        )
                        if (sourceFailure != null) throw ProfileInstallException(sourceFailure)
                    }
                    when (outcome) {
                        ProfileInstallOutcome.CONFIRM -> {
                            val confirmation = result.confirmationIntent()
                                ?: throw ProfileInstallUnconfirmedException()
                            // Wait for the UI to launch Android's prompt before starting the next callback deadline.
                            confirm(confirmation)
                        }
                        ProfileInstallOutcome.SUCCESS -> break
                        ProfileInstallOutcome.CANCELLED -> throw ProfileInstallException(
                            R.string.install_cancelled,
                            result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                        )
                        ProfileInstallOutcome.BLOCKED -> throw ProfileInstallException(
                            R.string.install_blocked,
                            result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                        )
                        ProfileInstallOutcome.FAILED -> throw ProfileInstallException(
                            R.string.install_system_failure,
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
        return try {
            prepared.writeExpansions()
            null
        } catch (failure: IOException) {
            context.getString(R.string.install_expansion_failed, failure.localizedMessage.orEmpty())
        } catch (failure: SecurityException) {
            context.getString(R.string.install_expansion_failed, failure.localizedMessage.orEmpty())
        }
    }

    private fun Intent.confirmationIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(Intent.EXTRA_INTENT)
        }
}

internal class ProfileInstallException(val messageId: Int, val detail: String? = null) : IOException()

internal class ProfileInstallUnconfirmedException(cause: Exception? = null) : IOException(cause)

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
): Int? = when {
    hasRestriction(UserManager.DISALLOW_INSTALL_APPS) -> R.string.install_apps_restricted
    sdk >= Build.VERSION_CODES.Q && hasRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY) ->
        R.string.install_source_restricted_globally
    hasRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) -> R.string.install_source_restricted
    !canRequest() -> R.string.install_source_missing
    else -> null
}

internal enum class ProfileInstallOutcome { CONFIRM, SUCCESS, CANCELLED, BLOCKED, FAILED }

internal fun profileInstallOutcome(status: Int): ProfileInstallOutcome = when (status) {
    PackageInstaller.STATUS_PENDING_USER_ACTION -> ProfileInstallOutcome.CONFIRM
    PackageInstaller.STATUS_SUCCESS -> ProfileInstallOutcome.SUCCESS
    PackageInstaller.STATUS_FAILURE_ABORTED -> ProfileInstallOutcome.CANCELLED
    PackageInstaller.STATUS_FAILURE_BLOCKED -> ProfileInstallOutcome.BLOCKED
    PackageInstaller.STATUS_FAILURE,
    PackageInstaller.STATUS_FAILURE_INVALID,
    PackageInstaller.STATUS_FAILURE_CONFLICT,
    PackageInstaller.STATUS_FAILURE_STORAGE,
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
    PackageInstaller.STATUS_FAILURE_TIMEOUT -> ProfileInstallOutcome.FAILED
    else -> throw ProfileInstallUnconfirmedException()
}
