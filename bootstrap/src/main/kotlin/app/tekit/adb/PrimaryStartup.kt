package app.tekit.adb

import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Verifies that this request reached the Primary page in the installed APK. */
internal class PrimaryStartup(private val userId: Int, versionCode: Int) {
    val request = "${UUID.randomUUID()}:$userId:$versionCode"

    fun awaitReceipt() {
        val provider = ShellProvider(Endpoints.PRIMARY_STARTUP_AUTHORITY, userId)
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "primary-startup-receipt").apply { isDaemon = true }
        }
        val timeout = Endpoints.PRIMARY_STARTUP_TIMEOUT_MS
        val deadline = SystemClock.elapsedRealtime() + timeout
        val timeoutMessage = "Primary in user $userId did not report startup readiness within $timeout ms"
        try {
            worker.submit(Callable<Unit> {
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
            throw BootstrapFailure("could not verify Primary startup in user $userId: ${cause.describe()}", cause)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BootstrapFailure("interrupted while verifying Primary startup in user $userId", failure)
        } finally {
            worker.shutdownNow()
        }
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 200L
    }
}

internal fun requirePrimaryLaunchAccepted(result: ShellResult, component: String, userId: Int) {
    // Android can report "Status: timeout" while the activity is still starting.
    val failure = when {
        result.timedOut -> "am start timed out"
        result.exitCode != 0 -> "am start exited with code ${result.exitCode}"
        result.output.contains("Error:") -> "Android refused the activity start"
        else -> return
    }
    throw BootstrapFailure("could not start $component as user $userId: $failure")
}
