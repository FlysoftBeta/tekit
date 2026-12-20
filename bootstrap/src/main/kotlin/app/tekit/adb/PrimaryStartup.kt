package app.tekit.adb

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.ServiceManager
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal sealed class PrimaryPage(val activity: String) {
    object Settings : PrimaryPage("${Endpoints.APP_PACKAGE}.SettingsActivity")
}

/** Starts tekit's Primary in the work profile and awaits the matching page receipt. */
internal class PrimaryStartup(private val userId: Int, versionCode: Int) {
    init {
        require(userId in 1..Endpoints.MAX_USER_ID) { "invalid Primary work profile user ID $userId" }
        require(versionCode > 0) { "invalid Primary version code $versionCode" }
    }

    internal val request = "${UUID.randomUUID()}:$userId:$versionCode"

    fun open(page: PrimaryPage, appConfigBase64: String? = null) {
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
                startActivity(activityManager, page, appConfigBase64)
                while (SystemClock.elapsedRealtime() < deadline) {
                    val reply = provider.call(Endpoints.PRIMARY_STARTUP_METHOD, request)
                    if (reply != null) {
                        if (reply.getString(Endpoints.PRIMARY_STARTUP_RECEIPT) != request) {
                            throw BootstrapFailure("Primary returned a mismatched startup receipt for user $userId")
                        }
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

    private fun startActivity(activityManager: IActivityManager, page: PrimaryPage, appConfigBase64: String?) {
        val component = ComponentName(Endpoints.APP_PACKAGE, page.activity)
        val intent = Intent().apply {
            setComponent(component)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST, request)
            if (appConfigBase64 != null) putExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG, appConfigBase64)
        }
        val result = activityManager.startActivityAsUser(
            null, null, intent, null, null, null, 0, 0, null, null, userId,
        )
        requirePrimaryLaunchAccepted(result, component.flattenToShortString(), userId)
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 200L
    }
}

internal fun requirePrimaryLaunchAccepted(result: Int, component: String, userId: Int) {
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
