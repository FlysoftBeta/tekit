package app.tekit.adb

import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Observes whether the selected Primary reports a ready Daemon session. */
internal class PrimaryDaemonObservation(private val userId: Int) {
    @Suppress("DEPRECATION")
    fun awaitReady(timeoutMs: Int): Boolean {
        val provider = ShellProvider(Endpoints.PRIMARY_STARTUP_AUTHORITY, userId)
        return awaitReady(timeoutMs, SystemClock::elapsedRealtime) {
            val reply = provider.call(Endpoints.PRIMARY_DAEMON_SESSION_METHOD, BuildConfig.PRODUCT_VERSION)
                ?: return@awaitReady false
            requireDaemonSessionReady(reply.keySet(), userId) { reply[it] }
            true
        }
    }

    internal fun awaitReady(
        timeoutMs: Int,
        elapsedRealtime: () -> Long,
        queryReady: () -> Boolean,
    ): Boolean {
        val deadline = elapsedRealtime() + timeoutMs
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "primary-daemon-observation").apply { isDaemon = true }
        }
        try {
            val observation = worker.submit(Callable {
                while (elapsedRealtime() < deadline) {
                    if (queryReady()) return@Callable elapsedRealtime() < deadline
                    val delay = minOf(deadline - elapsedRealtime(), RETRY_INTERVAL_MS)
                    if (delay > 0) Thread.sleep(delay)
                }
                false
            })
            return observation.get(
                (deadline - elapsedRealtime()).coerceAtLeast(0),
                TimeUnit.MILLISECONDS,
            )
        } catch (_: TimeoutException) {
            return false
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            if (cause is BootstrapFailure) throw cause
            throw BootstrapFailure("could not query the Primary Daemon session for user $userId: ${cause.describe()}", cause)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BootstrapFailure("interrupted while observing the Primary Daemon session for user $userId", failure)
        } finally {
            worker.shutdownNow()
        }
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 500L
    }
}

internal fun requireDaemonSessionReady(
    replyFields: Set<String>,
    userId: Int,
    readField: (String) -> Any?,
) {
    val field = Endpoints.PRIMARY_DAEMON_READY_USER
    val readyUserId = if (replyFields.singleOrNull() == field) readField(field) else null
    if (readyUserId !is Int) {
        throw BootstrapFailure("Primary returned a malformed Daemon session reply for user $userId")
    }
    if (readyUserId != userId) {
        throw BootstrapFailure("Primary returned a Daemon session for user $readyUserId instead of user $userId")
    }
}
