package app.tekit.daemon.core

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lifecycle owner of the tekrootd link. tekrootd outlives every teksystemd instance, so this class
 * reconnects with the persisted token and only launches the daemon when the link is absent. The
 * token is fixed for the lifetime of the process: regenerating it on every retry would race a
 * rootd that was already spawned with the previous one.
 */
internal class RootdLink(private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private val token = AtomicReference(RootdLauncher.readToken() ?: RootdLauncher.newToken())
    private var current: RootdClient? = null

    @Volatile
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
                Log.w(TAG, "could not close the tekrootd link: ${failure.message}")
            }
        }
    }

    /** The open link if tekrootd is already connected; never launches it. */
    suspend fun currentOrNull(): RootdClient? = mutex.withLock {
        current?.takeIf { it.isOpen() }
    }

    /** Reconnects, launching tekrootd through the engineering-mode command service if needed. */
    suspend fun client(): RootdClient {
        val existing = withTimeoutOrNull(START_TIMEOUT_MS) {
            mutex.withLock {
                current?.takeIf { it.isOpen() }?.let { return@withLock it }
                connectOrLaunch().also { current = it }
            }
        }
        return existing ?: throw RpcException(ErrorCode.TIMEOUT, "tekrootd did not come online")
    }

    private suspend fun connectOrLaunch(): RootdClient {
        val value = token.get()
        if (RootdLauncher.readToken() != null) {
            try {
                return connect(value)
            } catch (failure: RpcException) {
                if (failure.isVersionMismatch()) {
                    // A 0.15 tekrootd (UTF-8 token, protocol v2) may still own the abstract socket
                    // after a self update. Ask it to shut down through its own protocol first.
                    Log.w(TAG, "a 0.15 tekrootd is still running; shutting it down before relaunching")
                    shutdownLegacyRootd(value)
                } else if (failure.retryableLink()) {
                    Log.w(TAG, "could not reconnect to tekrootd: ${failure.message}")
                } else {
                    throw failure
                }
            }
        }
        // Not running (or just shut down): spawn it through the engineering-mode command service.
        // The daemon needs a moment to bind its socket after the command was accepted, so keep
        // reconnecting instead of treating the first refusal as fatal.
        RootdLauncher.launch(value)
        val client = connectAfterLaunch(value)
        persistToken(client, value)
        return client
    }

    private suspend fun connectAfterLaunch(value: String): RootdClient {
        val deadline = System.currentTimeMillis() + LAUNCH_CONNECT_TIMEOUT_MS
        var last: RpcException? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                return connect(value)
            } catch (failure: RpcException) {
                if (!failure.retryableLink()) throw failure
                last = failure
            }
            delay(LAUNCH_CONNECT_RETRY_MS)
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "tekrootd did not listen after the cmd_skt launch: ${last?.message ?: "no connection"}",
        )
    }

    private suspend fun connect(value: String): RootdClient = RootdClient.connect(value, scope) { reason ->
        scope.launch(Dispatchers.IO) { dropClosed() }
        Log.w(TAG, "tekrootd link closed: $reason")
    }

    private suspend fun persistToken(client: RootdClient, value: String) {
        try {
            client.fileWrite(Endpoints.TOKEN_PATH, offset = 0, truncate = true, data = value.toByteArray(Charsets.UTF_8))
            client.chmod(Endpoints.TOKEN_PATH, 0x1A4)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not persist the tekrootd token: ${failure.message}")
        }
    }

    /**
     * Protocol v2 is only used for the one transition from an already deployed 0.15 install to
     * this release: the old tekrootd validates HELLO version 2 and exits on op 8.
     */
    private suspend fun shutdownLegacyRootd(value: String) = withContext(Dispatchers.IO) {
        val socket = LocalSocket()
        try {
            socket.inputStream
            socket.soTimeout = LEGACY_TIMEOUT_MS
            socket.connect(LocalSocketAddress(Endpoints.ROOTD_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            val input = DataInputStream(socket.inputStream)
            val output = DataOutputStream(socket.outputStream)
            writeLegacyHello(output, value)
            val ack = RootdProtocol.read(input)
            if (ack.type != RootdProtocol.HELLO_ACK) return@withContext
            ack.reader.requireEnd()
            RootdProtocol.writeRequest(output, id = 1, op = LEGACY_OP_SHUTDOWN) {}
            try {
                RootdProtocol.read(input)
            } catch (failure: RpcException) {
                // The old daemon may close the link straight after shutting down.
            }
        } catch (failure: Exception) {
            Log.w(TAG, "could not shut down the 0.15 tekrootd: ${failure.message}")
        } finally {
            try {
                socket.close()
            } catch (failure: java.io.IOException) {
                // Closing is the release point.
            }
        }
        delay(LEGACY_SETTLE_MS)
    }

    private fun writeLegacyHello(output: DataOutputStream, value: String) {
        val payload = ByteArrayOutputStream()
        val data = DataOutputStream(payload)
        data.writeByte(RootdProtocol.HELLO)
        data.writeShort(LEGACY_PROTOCOL_VERSION)
        Writer(data).apply {
            string(value)
            u32(android.system.Os.getpid())
            u32(android.system.Os.getuid())
        }
        data.flush()
        RootdProtocol.writePayload(output, payload.toByteArray())
    }

    private suspend fun dropClosed() {
        mutex.withLock {
            if (current?.isOpen() == false) current = null
        }
    }

    suspend fun <R> withClient(block: suspend (RootdClient) -> R): R = block(client())

    private fun RpcException.retryableLink(): Boolean =
        code == ErrorCode.TIMEOUT || code == ErrorCode.UNAVAILABLE || code == ErrorCode.DISCONNECTED

    private fun RpcException.isVersionMismatch(): Boolean =
        code == ErrorCode.PROTOCOL || code == ErrorCode.BAD_REQUEST || code == ErrorCode.PERMISSION_DENIED

    private companion object {
        const val TAG = "teksystemd-rootd"
        const val RETRY_MS = 2_000L
        const val START_TIMEOUT_MS = 45_000L
        const val LAUNCH_CONNECT_TIMEOUT_MS = 10_000L
        const val LAUNCH_CONNECT_RETRY_MS = 200L
        const val LEGACY_PROTOCOL_VERSION = 2
        const val LEGACY_OP_SHUTDOWN = 8
        const val LEGACY_TIMEOUT_MS = 3_000
        const val LEGACY_SETTLE_MS = 800L
    }
}
