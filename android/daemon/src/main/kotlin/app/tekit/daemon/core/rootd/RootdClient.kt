package app.tekit.daemon.core.rootd

import android.net.LocalSocket
import android.net.LocalSocketAddress
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HelperStatus
import app.tekit.protocol.PingResult
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.protocol.transient
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class FileStat(val exists: Boolean, val size: Long, val mode: Int)

/**
 * One established link to tekrootd. tekrootd handles one request at a time, so the client keeps at
 * most one request on the wire: its reply is due within [RootdProtocol.REPLY_TIMEOUT_MS] of being
 * sent. A request that misses that bound means tekrootd is hung; the link is closed and the request
 * fails with TIMEOUT (it may or may not have run). A caller that is cancelled while waiting leaves
 * the link open; its late reply is discarded by id.
 */
internal class RootdClient(
    private val socket: LocalSocket,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val scope: CoroutineScope,
    private val onClosed: (String) -> Unit,
    val pid: Int,
    val uid: Int,
    val processName: String,
) : Closeable {
    private class InFlight(val id: Int, val op: Int, val reply: CompletableDeferred<Frame>, val deadline: Long)

    private val requestMutex = Mutex()

    /** Guarded by [requestMutex]. */
    private var abandoned: InFlight? = null
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Frame>>()
    private val nextId = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val closedSignal = CompletableDeferred<String>()
    private val reader: Job = scope.launch(Dispatchers.IO) { readLoop() }

    fun isOpen(): Boolean = !closed.get()

    suspend fun ping(): PingResult {
        val reader = request(RootdProtocol.OP_PING)
        val pid = reader.u32()
        val uid = reader.u32()
        val name = reader.string()
        reader.requireEnd()
        return PingResult(Role.ROOTD, pid, uid, 0, name)
    }

    suspend fun openHelper(role: Int, uid: Int): HelperStatus {
        val reader = request(RootdProtocol.OP_OPEN_HELPER) {
            u8(role)
            u32(uid)
        }
        val pid = reader.u32()
        val openedUid = reader.u32()
        reader.requireEnd()
        return HelperStatus(helperRole(role), pid, openedUid)
    }

    suspend fun closeHelper(role: Int) {
        request(RootdProtocol.OP_CLOSE_HELPER) { u8(role) }.requireEnd()
    }

    suspend fun listHelpers(): List<HelperStatus> {
        val reader = request(RootdProtocol.OP_LIST_HELPERS)
        val count = reader.u32()
        val helpers = buildList {
            repeat(count) {
                val role = helperRole(reader.u8())
                val pid = reader.u32()
                val uid = reader.u32()
                add(HelperStatus(role, pid, uid))
            }
        }
        reader.requireEnd()
        return helpers
    }

    suspend fun forward(role: Int, payload: ByteArray): ByteArray {
        val reader = request(RootdProtocol.OP_FORWARD) {
            u8(role)
            blob(payload)
        }
        val reply = reader.blob()
        reader.requireEnd()
        return reply
    }

    suspend fun fileWrite(path: String, offset: Long, truncate: Boolean, data: ByteArray): Long {
        val reader = request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_WRITE)
            string(path)
            u64(offset)
            u8(if (truncate) 1 else 0)
            blob(data)
        }
        val written = reader.u64()
        reader.requireEnd()
        return written
    }

    suspend fun fileRead(path: String): ByteArray {
        val reader = request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_READ)
            string(path)
        }
        val content = reader.blob()
        reader.requireEnd()
        return content
    }

    suspend fun mkdir(path: String, mode: Int) {
        request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_MKDIR)
            string(path)
            u32(mode)
        }.requireEnd()
    }

    suspend fun rename(from: String, to: String) {
        request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_RENAME)
            string(from)
            string(to)
        }.requireEnd()
    }

    /** Atomically swaps two existing paths; both keep their names. */
    suspend fun exchange(first: String, second: String) {
        request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_EXCHANGE)
            string(first)
            string(second)
        }.requireEnd()
    }

    suspend fun remove(path: String, recursive: Boolean) {
        request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_REMOVE)
            string(path)
            u8(if (recursive) 1 else 0)
        }.requireEnd()
    }

    suspend fun chmod(path: String, mode: Int) {
        request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_CHMOD)
            string(path)
            u32(mode)
        }.requireEnd()
    }

    suspend fun stat(path: String): FileStat {
        val reader = request(RootdProtocol.OP_FILE) {
            u8(RootdProtocol.FILE_STAT)
            string(path)
        }
        val exists = reader.u8() != 0
        val size = reader.u64()
        val mode = reader.u32()
        reader.requireEnd()
        return FileStat(exists, size, mode)
    }

    suspend fun shutdown() {
        request(RootdProtocol.OP_SHUTDOWN).requireEnd()
    }

    private suspend fun request(op: Int, body: Writer.() -> Unit = {}): Reader {
        val frame = requestMutex.withLock {
            awaitAbandoned()
            val id = nextId.getAndIncrement()
            val deferred = CompletableDeferred<Frame>()
            val deadline = System.nanoTime() + REPLY_TIMEOUT_NS
            pending[id] = deferred
            var keepPending = false
            try {
                try {
                    RootdProtocol.writeRequest(output, id, op, body)
                } catch (failure: IOException) {
                    throw RpcException(
                        ErrorCode.DISCONNECTED,
                        "could not write to tekrootd: ${failure.describe()}",
                        failure,
                    )
                }
                withTimeoutOrNull(RootdProtocol.REPLY_TIMEOUT_MS) { deferred.await() } ?: throw hung(op)
            } catch (cancelled: CancellationException) {
                if (!deferred.isCompleted) {
                    abandoned = InFlight(id, op, deferred, deadline)
                    keepPending = true
                }
                throw cancelled
            } finally {
                if (!keepPending) pending.remove(id)
            }
        }
        if (frame.type == RootdProtocol.ERROR) {
            throw errorFrom(frame.reader)
        }
        if (frame.type != RootdProtocol.RESPONSE) {
            throw RpcException(ErrorCode.PROTOCOL, "unexpected tekrootd frame ${frame.type}")
        }
        return frame.reader
    }

    /**
     * A request whose caller was cancelled is still running in tekrootd; the next request goes on
     * the wire only after its reply, within that request's own deadline. Runs under [requestMutex].
     */
    private suspend fun awaitAbandoned() {
        val previous = abandoned ?: return
        val remainingMs = (previous.deadline - System.nanoTime()) / 1_000_000
        // Cancellation here leaves [abandoned] set for the next request; a closed link fails the
        // await with DISCONNECTED.
        val answered = remainingMs > 0 &&
            withTimeoutOrNull(remainingMs) { previous.reply.await() } != null
        abandoned = null
        pending.remove(previous.id)
        if (!answered) throw hung(previous.op)
    }

    private fun hung(op: Int): RpcException {
        val reason = "tekrootd did not answer op $op within ${RootdProtocol.REPLY_TIMEOUT_MS} ms"
        closeWith(reason)
        return RpcException(ErrorCode.TIMEOUT, reason)
    }

    /** Every way the read loop ends closes the link, so no request waits for a dead reader. */
    private fun readLoop() {
        val reason = try {
            readFrames()
        } catch (failure: RpcException) {
            failure.describe()
        } catch (failure: IOException) {
            "tekrootd link failed: ${failure.describe()}"
        } catch (failure: RuntimeException) {
            "tekrootd reader failed: ${failure.describe()}"
        }
        closeWith(reason)
    }

    private fun readFrames(): Nothing {
        while (true) {
            dispatch(RootdProtocol.read(input))
        }
    }

    private fun dispatch(frame: Frame) {
        when (frame.type) {
            RootdProtocol.RESPONSE, RootdProtocol.ERROR -> {
                val id = frame.reader.u32()
                pending[id]?.complete(frame)
            }
            RootdProtocol.EVENT -> {
                if (frame.reader.u32() != 0) {
                    throw RpcException(ErrorCode.PROTOCOL, "tekrootd event frame must carry id 0")
                }
                val event = frame.reader.u8()
                val payload = Reader(frame.reader.blob())
                if (event == RootdProtocol.EVENT_HELPER_EXIT) {
                    // role u8, pid u32, uid u32, exit code u32. Helpers are reopened on demand.
                    payload.u8()
                    payload.u32()
                    payload.u32()
                    payload.u32()
                }
                payload.requireEnd()
                frame.reader.requireEnd()
            }
            else -> throw RpcException(ErrorCode.PROTOCOL, "unexpected tekrootd frame ${frame.type}")
        }
    }

    /** The one release point: closes the socket, fails every waiting request and reports why. */
    private fun closeWith(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        try {
            socket.close()
        } catch (failure: IOException) {
            // Nothing remains to release.
        }
        val error = RpcException(ErrorCode.DISCONNECTED, reason)
        for ((_, reply) in pending) {
            reply.completeExceptionally(error)
        }
        pending.clear()
        closedSignal.complete(reason)
        onClosed(reason)
    }

    /** Suspends until the link is closed, by either side, and returns why. */
    suspend fun awaitClosed(): String = closedSignal.await()

    override fun close() {
        closeWith("tekrootd link closed by teksystemd")
        reader.cancel()
    }

    companion object {
        private const val LAUNCH_HELLO_TIMEOUT_MS = 5_000L
        private const val TIMEOUT_SLACK_MS = 50L
        private const val REPLY_TIMEOUT_NS = RootdProtocol.REPLY_TIMEOUT_MS * 1_000_000
        private const val RETRY_MS = 200L

        fun helperRole(role: Int): Role = when (role) {
            RootdProtocol.HELPER_FILED -> Role.FILED
            RootdProtocol.HELPER_STORE -> Role.MDMSTORE
            RootdProtocol.HELPER_SERVICE -> Role.MDMSERVICE
            else -> throw RpcException(ErrorCode.PROTOCOL, "unknown helper role $role")
        }

        /**
         * One connection attempt. Nothing listening is UNAVAILABLE at once; a tekrootd that accepts
         * but does not answer the hello within [helloTimeoutMs] is TIMEOUT. tekrootd answers a new
         * controller only between requests, and a request takes up to
         * [RootdProtocol.REPLY_TIMEOUT_MS], so a busy tekrootd needs that long to look alive.
         */
        fun connectOnce(
            token: String,
            scope: CoroutineScope,
            helloTimeoutMs: Long,
            onClosed: (String) -> Unit,
        ): RootdClient {
            val socket = LocalSocket()
            try {
                try {
                    socket.connect(LocalSocketAddress(Endpoints.ROOTD_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                } catch (failure: IOException) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "nothing listens on the tekrootd socket: ${failure.describe()}", failure)
                }
                socket.soTimeout = helloTimeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                val input = DataInputStream(socket.inputStream)
                val output = DataOutputStream(socket.outputStream)
                val started = System.currentTimeMillis()
                val frame = try {
                    RootdProtocol.writeHello(output, token, android.system.Os.getpid(), android.system.Os.getuid())
                    RootdProtocol.read(input)
                } catch (failure: IOException) {
                    // A receive timeout surfaces as a plain IOException on LocalSocket.
                    val waited = System.currentTimeMillis() - started
                    if (waited >= helloTimeoutMs - TIMEOUT_SLACK_MS) {
                        throw RpcException(ErrorCode.TIMEOUT, "tekrootd did not answer the hello within $helloTimeoutMs ms", failure)
                    }
                    throw RpcException(ErrorCode.DISCONNECTED, "the tekrootd hello failed: ${failure.describe()}", failure)
                }
                if (frame.type == RootdProtocol.ERROR) {
                    frame.reader.u32()
                    throw errorFrom(frame.reader)
                }
                if (frame.type != RootdProtocol.HELLO_ACK) {
                    throw RpcException(ErrorCode.PROTOCOL, "expected hello_ack, got ${frame.type}")
                }
                val pid = frame.reader.u32()
                val uid = frame.reader.u32()
                val name = frame.reader.string()
                frame.reader.requireEnd()
                if (name != Role.ROOTD.processName) {
                    throw RpcException(ErrorCode.PROTOCOL, "unexpected root daemon process '$name'")
                }
                socket.soTimeout = 0
                return RootdClient(socket, input, output, scope, onClosed, pid, uid, name)
            } catch (failure: Throwable) {
                try {
                    socket.close()
                } catch (closeFailure: IOException) {
                    // Nothing remains to release.
                }
                throw failure
            }
        }

        /** Retries [connectOnce] while nothing listens yet, until [timeoutMs] after a launch. */
        suspend fun connectAfterLaunch(
            token: String,
            scope: CoroutineScope,
            timeoutMs: Long,
            onClosed: (String) -> Unit,
        ): RootdClient {
            val deadline = System.currentTimeMillis() + timeoutMs
            var lastFailure: RpcException? = null
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                try {
                    return connectOnce(token, scope, minOf(LAUNCH_HELLO_TIMEOUT_MS, remaining), onClosed)
                } catch (failure: RpcException) {
                    lastFailure = failure
                    if (!failure.code.transient) throw failure
                }
                delay(minOf(RETRY_MS, maxOf(deadline - System.currentTimeMillis(), 1)))
            }
            throw RpcException(
                ErrorCode.TIMEOUT,
                "could not connect to tekrootd: ${lastFailure?.message ?: "timed out"}",
                lastFailure,
            )
        }
    }
}
