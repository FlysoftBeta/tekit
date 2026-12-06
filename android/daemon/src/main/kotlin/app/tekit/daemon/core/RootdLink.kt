package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lifecycle owner of the tekrootd link. tekrootd outlives every teksystemd instance, so this class
 * reconnects with the persisted token and only launches the daemon when the link is absent. The
 * token is fixed for the lifetime of the process: regenerating it on every retry would race a
 * rootd that was already spawned with the previous one.
 *
 * A launch is a fire-and-forget command to the vendor command service, so a failed attempt is
 * retried with another launch until the caller's deadline. The mutex makes one connection attempt
 * at a time; callers that arrive while an attempt is running wait for it and then reuse the link.
 */
internal class RootdLink(private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private val token = AtomicReference(RootdLauncher.readToken() ?: RootdLauncher.newToken())

    @Volatile
    private var current: RootdClient? = null

    @Volatile
    private var closed = false

    fun start() {
        scope.launch(Dispatchers.IO) {
            while (!closed) {
                try {
                    client(BACKGROUND_TIMEOUT_MS)
                } catch (failure: RpcException) {
                    Log.w(TAG, "tekrootd is not available yet: ${failure.describe()}")
                }
                if (!closed) {
                    delay(RETRY_MS)
                }
            }
        }
    }

    fun stop() {
        closed = true
        scope.launch(Dispatchers.IO) {
            val client = mutex.withLock {
                val old = current
                current = null
                old
            }
            try {
                client?.close()
            } catch (failure: RuntimeException) {
                // Nothing remains to release.
                Log.w(TAG, "could not close the tekrootd link: ${failure.describe()}")
            }
        }
    }

    /**
     * Closes the link for good and stops the connected tekrootd; nothing reconnects or relaunches
     * it afterwards. Uninstalling tekit uses it once the deployment directory is gone.
     */
    suspend fun shutdown() {
        closed = true
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val old = current?.takeIf { it.isOpen() }
                current = null
                if (old != null) {
                    try {
                        old.shutdown()
                    } finally {
                        old.close()
                    }
                }
            }
        }
    }

    /**
     * Stops the running tekrootd and launches `current/tekrootd` again with the same token. The
     * self update uses it once the new release is active, so the new binary replaces the old one
     * without a reboot.
     */
    suspend fun restart(): RootdClient {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val old = current?.takeIf { it.isOpen() }
                current = null
                if (old != null) {
                    try {
                        old.shutdown()
                    } finally {
                        old.close()
                    }
                    // tekrootd closes its listener as it exits; give it the moment before relaunching.
                    delay(RESTART_SETTLE_MS)
                }
            }
        }
        return client()
    }

    /** The open link if tekrootd is already connected; never launches it. */
    suspend fun currentOrNull(): RootdClient? = current?.takeIf { it.isOpen() }

    /** Reconnects or relaunches tekrootd until the boot budget is exhausted. */
    suspend fun client(): RootdClient = client(CLIENT_TIMEOUT_MS)

    private suspend fun client(timeoutMs: Long): RootdClient {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: RpcException? = null
        while (!closed) {
            current?.takeIf { it.isOpen() }?.let { return it }
            if (System.currentTimeMillis() >= deadline) {
                break
            }
            try {
                val client = withContext(Dispatchers.IO) {
                    mutex.withLock {
                        current?.takeIf { it.isOpen() } ?: connectOrLaunch(deadline).also {
                            current = it
                            Log.i(TAG, "connected to tekrootd (pid ${it.pid}, uid ${it.uid})")
                        }
                    }
                }
                return client
            } catch (failure: RpcException) {
                last = failure
                if (!failure.retryableLink()) {
                    throw failure
                }
                Log.w(TAG, "could not bring tekrootd online: ${failure.describe()}")
                val remaining = deadline - System.currentTimeMillis()
                if (remaining > 0) {
                    delay(minOf(RETRY_MS, remaining))
                }
            }
        }
        if (closed) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekrootd link is closed")
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "tekrootd did not come online within ${timeoutMs / 1000}s" +
                (last?.let { ": ${it.message}" } ?: ""),
            last,
        )
    }

    private suspend fun connectOrLaunch(deadline: Long): RootdClient {
        ensureOpen()
        val value = token.get()
        if (RootdLauncher.readToken() != null) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining > 0) {
                try {
                    return connect(value, minOf(RECONNECT_TIMEOUT_MS, remaining))
                } catch (failure: RpcException) {
                    // A tekrootd of another release answers UNAVAILABLE and exits (the yield rule
                    // of docs/upgrade.md), so it falls through to the launch like a missing one.
                    // One that rejects this token was started with a token that is lost; the
                    // launched tekrootd replaces it.
                    if (!failure.retryableLink() && failure.code != ErrorCode.PERMISSION_DENIED) throw failure
                    Log.w(TAG, "could not reconnect to tekrootd: ${failure.describe()}")
                }
            }
        }
        ensureOpen()
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) {
            throw RpcException(ErrorCode.TIMEOUT, "no time left to launch tekrootd")
        }
        Log.i(TAG, "tekrootd is not running; launching it through cmd_skt")
        RootdLauncher.launch(value)
        val client = connectAfterLaunch(value, minOf(LAUNCH_CONNECT_TIMEOUT_MS, remaining))
        persistToken(client, value)
        return client
    }

    private suspend fun connectAfterLaunch(value: String, timeoutMs: Long): RootdClient = try {
        connect(value, timeoutMs)
    } catch (failure: RpcException) {
        if (!failure.retryableLink()) {
            throw failure
        }
        val detail = RootdLauncher.launchDetail()
        throw RpcException(
            ErrorCode.TIMEOUT,
            "tekrootd did not listen after the cmd_skt launch: ${failure.describe()}; $detail",
            failure,
        )
    }

    private suspend fun connect(value: String, timeoutMs: Long): RootdClient =
        RootdClient.connect(value, scope, timeoutMs) { reason ->
            scope.launch(Dispatchers.IO) { dropClosed() }
            Log.w(TAG, "tekrootd link closed: $reason")
        }

    private suspend fun persistToken(client: RootdClient, value: String) {
        try {
            client.fileWrite(Endpoints.TOKEN_PATH, offset = 0, truncate = true, data = value.toByteArray(Charsets.UTF_8))
            client.chmod(Endpoints.TOKEN_PATH, 0x1A4)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not persist the tekrootd token: ${failure.describe()}")
        }
    }

    private suspend fun dropClosed() {
        mutex.withLock {
            if (current?.isOpen() == false) {
                current = null
            }
        }
    }

    private fun ensureOpen() {
        if (closed) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekrootd link is closed")
        }
    }

    suspend fun <R> withClient(block: suspend (RootdClient) -> R): R =
        withContext(Dispatchers.IO) { block(client()) }

    private fun RpcException.retryableLink(): Boolean =
        code == ErrorCode.TIMEOUT || code == ErrorCode.UNAVAILABLE || code == ErrorCode.DISCONNECTED

    private companion object {
        const val TAG = "teksystemd-rootd"
        const val RETRY_MS = 2_000L
        const val CLIENT_TIMEOUT_MS = 60_000L
        const val BACKGROUND_TIMEOUT_MS = 15_000L
        const val RECONNECT_TIMEOUT_MS = 2_000L
        const val LAUNCH_CONNECT_TIMEOUT_MS = 10_000L
        const val RESTART_SETTLE_MS = 500L
    }
}
