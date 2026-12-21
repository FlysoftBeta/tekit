package app.tekit.adb

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.BadParcelableException
import android.os.Bundle
import android.os.ServiceManager
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest
import app.tekit.protocol.describe
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Starts Primary Settings in the work profile and awaits this launch's outcome. */
internal class PrimaryStartup(private val userId: Int) {
    fun open(appConfigBase64: String? = null, installCompanion: Boolean = true) {
        val request = PrimaryStartupRequest.newToken(userId, BuildConfig.PRODUCT_VERSION)
        val provider = ShellProvider(Endpoints.PRIMARY_STARTUP_AUTHORITY, userId)
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "primary-startup").apply { isDaemon = true }
        }
        val timeout = Endpoints.PRIMARY_STARTUP_TIMEOUT_MS
        val deadline = SystemClock.elapsedRealtime() + timeout
        val timeoutMessage = "Primary in user $userId did not report startup readiness within $timeout ms"
        try {
            worker.submit(Callable<Unit> {
                val activityManager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
                    ?: throw BootstrapFailure("the activity manager is unavailable")
                if (SystemClock.elapsedRealtime() >= deadline) throw BootstrapFailure(timeoutMessage)
                startActivity(activityManager, request, appConfigBase64, installCompanion)
                while (SystemClock.elapsedRealtime() < deadline) {
                    val reply = provider.call(Endpoints.PRIMARY_STARTUP_METHOD, request)
                    if (reply != null) {
                        requireStartupReady(reply, request)
                        if (SystemClock.elapsedRealtime() >= deadline) break
                        return@Callable Unit
                    }
                    SystemClock.sleep(RETRY_INTERVAL_MS)
                }
                throw BootstrapFailure(timeoutMessage)
            }).get(timeout, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            throw BootstrapFailure(timeoutMessage, failure)
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            if (cause is BootstrapFailure) throw cause
            throw BootstrapFailure("could not start or verify Primary in user $userId: ${cause.describe()}", cause)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BootstrapFailure("interrupted during Primary startup in user $userId", failure)
        } finally {
            worker.shutdownNow()
        }
    }

    @Suppress("DEPRECATION")
    private fun requireStartupReady(reply: Bundle, request: String) {
        try {
            requirePrimaryStartupReady(reply.keySet(), request, userId) { reply[it] as? String }
        } catch (_: BadParcelableException) {
            throw BootstrapFailure("Primary returned a malformed startup reply for user $userId")
        }
    }

    private fun startActivity(
        activityManager: IActivityManager,
        request: String,
        appConfigBase64: String?,
        installCompanion: Boolean,
    ) {
        val component = ComponentName(Endpoints.APP_PACKAGE, "${Endpoints.APP_PACKAGE}.SettingsActivity")
        val intent = Intent().apply {
            setComponent(component)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST, request)
            putExtra(Endpoints.EXTRA_INSTALL_COMPANION, installCompanion)
            if (appConfigBase64 != null) putExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG, appConfigBase64)
        }
        val result = activityManager.startActivityAsUser(
            null, null, intent, null, null, null, 0, 0, null, null, userId,
        )
        requireActivityLaunchAccepted(result, component.flattenToShortString(), userId)
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 200L
    }
}

internal fun requirePrimaryStartupReady(
    replyFields: Set<String>,
    request: String,
    userId: Int,
    readToken: (String) -> String?,
) {
    val field = replyFields.singleOrNull()
    if (field == null ||
        (field != Endpoints.PRIMARY_STARTUP_RECEIPT && field != Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED)
    ) {
        throw BootstrapFailure("Primary returned a malformed startup reply for user $userId")
    }
    if (readToken(field) != request) {
        throw BootstrapFailure("Primary returned a mismatched startup reply for user $userId")
    }
    if (field == Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED) {
        throw BootstrapFailure("Primary in user $userId could not prepare its product record")
    }
}

internal fun requireActivityLaunchAccepted(result: Int, component: String, userId: Int) {
    // Android queues the launch when app switches are temporarily suspended.
    when (result) {
        START_SUCCESS, START_TASK_TO_FRONT, START_DELIVERED_TO_TOP, START_SWITCHES_CANCELED -> return
        else -> throw BootstrapFailure("could not start $component as user $userId: Activity Manager result $result")
    }
}

private const val START_SUCCESS = 0
private const val START_TASK_TO_FRONT = 2
private const val START_DELIVERED_TO_TOP = 3
private const val START_SWITCHES_CANCELED = 100
