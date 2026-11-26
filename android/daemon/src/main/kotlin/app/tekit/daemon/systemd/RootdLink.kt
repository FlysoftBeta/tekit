package app.tekit.daemon.systemd

import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lifecycle owner of the tekrootd link. tekrootd outlives every teksystemd instance, so this class
 * reconnects with the persisted token and only launches the daemon when the link is absent. The
 * token is fixed for the lifetime of the process: regenerating it on every retry would race a
 * rootd that was already spawned with the previous one.
 */
internal class RootdLink(
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private val persisted = RootdLauncher.readToken() != null
    private val token = AtomicReference(RootdLauncher.readToken() ?: RootdLauncher.newToken())
    private var current: RootdClient? = null
    private var closed = false

    fun start() {
        scope.launch(Dispatchers.IO) {
            while (!closed) {
                try {
                    client()
                } catch (failure: RpcException) {
                    Log.w(TAG, "tekrootd is not available yet: ${failure.message}")
                }
                delay(RETRY_MS)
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
            }
        }
    }

    /** Reconnects, launching tekrootd through the engineering-mode command service if needed. */
    suspend fun client(): RootdClient {
        val existing = withTimeoutOrNull(START_TIMEOUT_MS) {
            mutex.withLock {
                current?.takeIf { it.isOpen() }?.let { return@withLock it }
                connectOrLaunch().also { current = it }
            }
        }
        return existing
            ?: throw RpcException(ErrorCode.TIMEOUT, "tekrootd did not come online")
    }

    private suspend fun connectOrLaunch(): RootdClient {
        val value = token.get()
        if (persisted || tokenFileExists()) {
            try {
                return connect(value)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.TIMEOUT &&
                    failure.code != ErrorCode.UNAVAILABLE &&
                    failure.code != ErrorCode.DISCONNECTED
                ) {
                    throw failure
                }
                Log.w(TAG, "could not reconnect to tekrootd: ${failure.message}")
            }
        }
        // Not running yet: spawn it through the engineering-mode command service.
        RootdLauncher.launch(value)
        val client = connect(value)
        persistToken(client, value)
        return client
    }

    private fun tokenFileExists(): Boolean = RootdLauncher.readToken() != null

    private suspend fun connect(value: String): RootdClient =
        RootdClient.connect(value, scope) { reason ->
            scope.launch(Dispatchers.IO) { dropClosed() }
            Log.w(TAG, "tekrootd link closed: $reason")
        }

    private suspend fun persistToken(client: RootdClient, value: String) {
        try {
            client.fileWrite(TOKEN_PATH, offset = 0, truncate = true, data = value.toByteArray(Charsets.UTF_8))
            client.chmod(TOKEN_PATH, 0x1A4)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not persist the tekrootd token: ${failure.message}")
        }
    }

    private suspend fun dropClosed() {
        mutex.withLock {
            if (current?.isOpen() == false) current = null
        }
    }

    suspend fun <R> withClient(block: suspend (RootdClient) -> R): R = block(client())

    private companion object {
        const val TAG = "teksystemd-rootd"
        const val RETRY_MS = 2_000L
        const val START_TIMEOUT_MS = 45_000L
        const val TOKEN_PATH = app.tekit.protocol.Endpoints.TOKEN_PATH
    }
}
