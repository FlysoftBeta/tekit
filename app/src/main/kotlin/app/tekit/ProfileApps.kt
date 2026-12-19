package app.tekit

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive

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
        val installer = context.packageManager.packageInstaller
        val apks = prepared.files(selected)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(prepared.base.packageName)
            setSize(apks.sumOf { it.size })
        }
        val id = installer.createSession(params)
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
                    session.commit(status)
                }
                while (true) {
                    val result = results.receive()
                    when (profileInstallOutcome(result.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE))) {
                        ProfileInstallOutcome.CONFIRM -> {
                            val confirmation = result.confirmationIntent()
                                ?: throw InstallPackageException(context.getString(R.string.install_confirmation_missing))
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
        } finally {
            runCatching { installer.abandonSession(id) }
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

internal enum class ProfileInstallOutcome { CONFIRM, SUCCESS, CANCELLED, BLOCKED, FAILED }

internal fun profileInstallOutcome(status: Int): ProfileInstallOutcome = when (status) {
    PackageInstaller.STATUS_PENDING_USER_ACTION -> ProfileInstallOutcome.CONFIRM
    PackageInstaller.STATUS_SUCCESS -> ProfileInstallOutcome.SUCCESS
    PackageInstaller.STATUS_FAILURE_ABORTED -> ProfileInstallOutcome.CANCELLED
    PackageInstaller.STATUS_FAILURE_BLOCKED -> ProfileInstallOutcome.BLOCKED
    else -> ProfileInstallOutcome.FAILED
}

/** A private callback for each active PackageInstaller session. */
class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        callbacks[intent.data]?.trySend(intent)
    }

    companion object {
        private val callbacks = ConcurrentHashMap<Uri, Channel<Intent>>()

        internal suspend fun awaitResult(
            context: Context,
            operation: suspend (IntentSender, Channel<Intent>) -> Unit,
        ) {
            val key = Uri.fromParts("tekit-install", UUID.randomUUID().toString(), null)
            val status = Intent(context, InstallStatusReceiver::class.java).setData(key)
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pending = PendingIntent.getBroadcast(context, 0, status, mutable)
            val results = Channel<Intent>(Channel.UNLIMITED)
            callbacks[key] = results
            try {
                operation(pending.intentSender, results)
            } finally {
                pending.cancel()
                callbacks.remove(key)
                results.close()
            }
        }
    }
}
