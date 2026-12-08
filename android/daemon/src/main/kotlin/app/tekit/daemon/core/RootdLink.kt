package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.protocol.transient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lifecycle owner of the tekrootd link. tekrootd outlives every teksystemd instance, so this class
 * reconnects with the persisted token and only launches the daemon when none answers. The token is
 * fixed for the lifetime of the process: regenerating it on every retry would race a rootd that
 * was already spawned with the previous one.
 *
 * tekrootd answers a new controller only between requests, so a reconnect waits as long as one
 * request may take before it calls a listening tekrootd dead; launching a replacement kills the old
 * one together with whatever it was doing. A socket nobody listens on is launched for at once.
 *
 * The mutex makes one connection attempt at a time; callers that arrive while an attempt is running
 * wait for it and then reuse the link.
 */
internal class RootdLink(private val scope: CoroutineScope) {
    private enum class Mode {
        /** Connects on demand; [start] also keeps a link up in the background. */
        OPEN,

        /** Another teksystemd instance is taking over; no link is made until [resumeLink]. */
        SUSPENDED,

        /** tekit is being removed; no link is ever made again. */
        CLOSED,
    }

    private val mutex = Mutex()
    private val token = RootdLauncher.readToken() ?: RootdLauncher.newToken()

    @Volatile
    private var mode = Mode.OPEN

    @Volatile
    private var current: RootdClient? = null

    /** Guarded by `this`: whether the background keeper is wanted, and the running one. */
    private var keepWanted = false
    private var keeper: Job? = null

    /** Keeps a link up in the background from now on: reconnects whenever the link closes. */
    fun start() {
        synchronized(this) {
            keepWanted = true
            launchKeeperLocked()
        }
    }

    private fun launchKeeperLocked() {
        if (!keepWanted || mode != Mode.OPEN || keeper?.isActive == true) return
        keeper = scope.launch(Dispatchers.IO) {
            while (mode == Mode.OPEN) {
                val client = try {
                    client(BACKGROUND_TIMEOUT_MS)
                } catch (failure: RpcException) {
                    Log.w(TAG, "tekrootd is not available yet: ${failure.describe()}")
                    delay(RETRY_MS)
                    continue
                }
                client.awaitClosed()
            }
        }
    }

    /**
     * Drops the link and makes none until [resumeLink]: the next teksystemd release connects while this
     * instance hands over, and tekrootd serves one controller, so the two must not take turns.
     */
    suspend fun suspendLink() {
        mode = Mode.SUSPENDED
        val running = synchronized(this) { keeper.also { keeper = null } }
        running?.cancelAndJoin()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                current?.close()
                current = null
            }
        }
    }

    /** Connects again after [suspendLink]: the handover did not happen. */
    fun resumeLink() {
        synchronized(this) {
            if (mode != Mode.SUSPENDED) return
            mode = Mode.OPEN
            launchKeeperLocked()
        }
    }

    /**
     * Closes the link for good and stops tekrootd; nothing reconnects or launches it afterwards.
     * Uninstalling tekit uses it once the deployment directory is gone. A tekrootd that is not
     * connected right now is reached by a reconnect, never by a launch.
     */
    suspend fun shutdown() {
        mode = Mode.CLOSED
        val running = synchronized(this) { keeper.also { keeper = null } }
        running?.cancelAndJoin()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val link = current?.takeIf { it.isOpen() } ?: try {
                    connect(RECONNECT_HELLO_TIMEOUT_MS)
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.UNAVAILABLE) throw failure
                    null
                }
                current = null
                if (link != null) {
                    try {
                        link.shutdown()
                    } finally {
                        link.close()
                    }
                }
            }
        }
    }

    /**
     * Stops the running tekrootd and launches `current/tekrootd` again with the same token. The
     * self update uses it once the new release is active, so the new binary replaces the old one
     * without a reboot. tekrootd stops listening as it exits, so the reconnect that follows finds
     * nothing listening and launches.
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
                }
            }
        }
        return client()
    }

    /** The open link if tekrootd is already connected; never launches it. */
    fun currentOrNull(): RootdClient? = current?.takeIf { it.isOpen() }

    /** Reconnects or relaunches tekrootd until the budget is exhausted. */
    suspend fun client(): RootdClient = client(CLIENT_TIMEOUT_MS)

    suspend fun <R> withClient(block: suspend (RootdClient) -> R): R =
        withContext(Dispatchers.IO) { block(client()) }

    private suspend fun client(timeoutMs: Long): RootdClient {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: RpcException? = null
        while (true) {
            ensureOpen()
            current?.takeIf { it.isOpen() }?.let { return it }
            if (System.currentTimeMillis() >= deadline) break
            try {
                return withContext(Dispatchers.IO) {
                    mutex.withLock {
                        current?.takeIf { it.isOpen() } ?: connectOrLaunch(deadline).also {
                            current = it
                            Log.i(TAG, "connected to tekrootd (pid ${it.pid}, uid ${it.uid})")
                        }
                    }
                }
            } catch (failure: RpcException) {
                last = failure
                if (!failure.code.transient || mode != Mode.OPEN) throw failure
                Log.w(TAG, "could not bring tekrootd online: ${failure.describe()}")
                val remaining = deadline - System.currentTimeMillis()
                if (remaining > 0) delay(minOf(RETRY_MS, remaining))
            }
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "tekrootd did not come online within ${timeoutMs / 1000}s" + (last?.let { ": ${it.message}" } ?: ""),
            last,
        )
    }

    private suspend fun connectOrLaunch(deadline: Long): RootdClient {
        ensureOpen()
        if (RootdLauncher.readToken() != null) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining > 0) {
                try {
                    return connect(minOf(RECONNECT_HELLO_TIMEOUT_MS, remaining))
                } catch (failure: RpcException) {
                    // Nothing listening, a tekrootd of another release (it answers UNAVAILABLE and
                    // exits, the yield rule of docs/upgrade.md), one that stopped answering, and one
                    // that rejects this token (it was started with a token that is lost) are all
                    // replaced by the launch.
                    if (!failure.code.transient && failure.code != ErrorCode.PERMISSION_DENIED) throw failure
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
        RootdLauncher.launch(token)
        val client = try {
            RootdClient.connectAfterLaunch(token, scope, minOf(LAUNCH_CONNECT_TIMEOUT_MS, remaining), ::onLinkClosed)
        } catch (failure: RpcException) {
            if (!failure.code.transient) throw failure
            throw RpcException(
                ErrorCode.TIMEOUT,
                "tekrootd did not listen after the cmd_skt launch: ${failure.describe()}; ${RootdLauncher.launchDetail()}",
                failure,
            )
        }
        persistToken(client)
        return client
    }

    private fun connect(helloTimeoutMs: Long): RootdClient =
        RootdClient.connectOnce(token, scope, helloTimeoutMs, ::onLinkClosed)

    private fun onLinkClosed(reason: String) {
        Log.w(TAG, "tekrootd link closed: $reason")
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                if (current?.isOpen() == false) current = null
            }
        }
    }

    private suspend fun persistToken(client: RootdClient) {
        try {
            client.fileWrite(Endpoints.TOKEN_PATH, offset = 0, truncate = true, data = token.toByteArray(Charsets.UTF_8))
            client.chmod(Endpoints.TOKEN_PATH, 0x1A4)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not persist the tekrootd token: ${failure.describe()}")
        }
    }

    private fun ensureOpen() {
        when (mode) {
            Mode.OPEN -> Unit
            Mode.SUSPENDED -> throw RpcException(ErrorCode.UNAVAILABLE, "the tekrootd link is suspended for a handover")
            Mode.CLOSED -> throw RpcException(ErrorCode.UNAVAILABLE, "the tekrootd link is closed")
        }
    }

    private companion object {
        const val TAG = "teksystemd-rootd"
        const val RETRY_MS = 2_000L
        const val CLIENT_TIMEOUT_MS = 90_000L
        const val BACKGROUND_TIMEOUT_MS = 90_000L

        /** One request's worth: a listening tekrootd answers a hello at the latest after it. */
        const val RECONNECT_HELLO_TIMEOUT_MS = RootdProtocol.REPLY_TIMEOUT_MS + 2_000L
        const val LAUNCH_CONNECT_TIMEOUT_MS = 10_000L
    }
}
