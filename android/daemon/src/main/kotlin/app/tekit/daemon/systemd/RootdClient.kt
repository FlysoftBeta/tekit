package app.tekit.daemon.systemd

import android.net.LocalSocket
import android.net.LocalSocketAddress
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HelperStatus
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

/** One established link to tekrootd. */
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
    private val writeMutex = Mutex()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Frame>>()
    private val nextId = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val reader: Job = scope.launch(Dispatchers.IO) { readLoop() }

    fun isOpen(): Boolean = !closed.get()

    suspend fun ping() = request(RootdProtocol.OP_PING).let {
        val pid = it.u32()
        val uid = it.u32()
        val name = it.string()
        it.requireEnd()
        app.tekit.protocol.PingResult(Role.ROOTD, pid, uid, 0, name)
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
        val reader = request(RootdProtocol.OP_FORWARD, FORWARD_TIMEOUT_MS) {
            u8(role)
            blob(payload)
        }
        val reply = reader.blob()
        reader.requireEnd()
        return reply
    }

    suspend fun fileWrite(path: String, offset: Long, truncate: Boolean, data: ByteArray): Long {
        val reader = request(RootdProtocol.OP_FILE, FILE_TIMEOUT_MS) {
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
        val reader = request(RootdProtocol.OP_FILE, FILE_TIMEOUT_MS) {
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

    suspend fun settingsPutSecure(key: String, value: String) {
        request(RootdProtocol.OP_ROOT, FILE_TIMEOUT_MS) {
            u8(RootdProtocol.ROOT_SETTINGS_PUT_SECURE)
            string(key)
            string(value)
        }.requireEnd()
    }

    suspend fun appOpsSet(packageName: String, op: String, mode: String) {
        request(RootdProtocol.OP_ROOT, FILE_TIMEOUT_MS) {
            u8(RootdProtocol.ROOT_APPOPS_SET)
            string(packageName)
            string(op)
            string(mode)
        }.requireEnd()
    }

    suspend fun startApp(component: String) {
        request(RootdProtocol.OP_ROOT, FILE_TIMEOUT_MS) {
            u8(RootdProtocol.ROOT_START_APP)
            string(component)
        }.requireEnd()
    }

    suspend fun readFileAsUid(uid: Int, path: String): ByteArray {
        val reader = request(RootdProtocol.OP_ROOT, FILE_TIMEOUT_MS) {
            u8(RootdProtocol.ROOT_READ_FILE_AS_UID)
            u32(uid)
            string(path)
        }
        val content = reader.blob()
        reader.requireEnd()
        return content
    }

    suspend fun reboot() {
        request(RootdProtocol.OP_ROOT, FILE_TIMEOUT_MS) {
            u8(RootdProtocol.ROOT_REBOOT)
        }.requireEnd()
    }

    fun respawnSystemd(delayMs: Int) {
        // The caller exits right after this; fire-and-forget on the writer thread.
        scope.launch(Dispatchers.IO) {
            try {
                request(RootdProtocol.OP_RESPAWN_SYSTEMD) { u32(delayMs) }.requireEnd()
            } catch (failure: RpcException) {
                // The daemon is exiting anyway; rootd logs the failure.
            }
        }
    }

    suspend fun shutdown() {
        request(RootdProtocol.OP_SHUTDOWN).requireEnd()
    }

    private suspend fun request(
        op: Int,
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
        body: Writer.() -> Unit = {},
    ): Reader {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<Frame>()
        pending[id] = deferred
        try {
            writeMutex.withLock {
                try {
                    RootdProtocol.writeRequest(output, id, op, body)
                } catch (failure: IOException) {
                    throw RpcException(ErrorCode.DISCONNECTED, "could not write to tekrootd: ${failure.message}", failure)
                }
            }
            val frame = withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw RpcException(ErrorCode.TIMEOUT, "tekrootd request timed out")
            if (frame.type == RootdProtocol.ERROR) {
                throw errorFrom(frame.reader)
            }
            if (frame.type != RootdProtocol.RESPONSE) {
                throw RpcException(ErrorCode.PROTOCOL, "unexpected tekrootd frame ${frame.type}")
            }
            return frame.reader
        } finally {
            pending.remove(id)
        }
    }

    private fun readLoop() {
        try {
            while (true) {
                val frame = RootdProtocol.read(input)
                when (frame.type) {
                    RootdProtocol.RESPONSE, RootdProtocol.ERROR -> {
                        val id = frame.reader.u32()
                        pending[id]?.complete(frame)
                    }
                    RootdProtocol.EVENT -> {
                        val id = frame.reader.u32()
                        val event = frame.reader.u8()
                        val payload = Reader(frame.reader.blob())
                        if (event == RootdProtocol.EVENT_HELPER_EXIT) {
                            // role u8, pid u32, uid u32, exit code u32. Helpers are reopened on demand.
                            payload.u8()
                            payload.u32()
                            payload.u32()
                            payload.u32()
                            payload.requireEnd()
                        } else {
                            payload.requireEnd()
                        }
                        check(id == 0) { "event frame must carry id 0" }
                    }
                    else -> throw RpcException(ErrorCode.PROTOCOL, "unexpected tekrootd frame ${frame.type}")
                }
            }
        } catch (failure: EOFException) {
            closeWith("tekrootd closed the link")
        } catch (failure: RpcException) {
            closeWith(failure.message ?: "tekrootd protocol failure")
        } catch (failure: IOException) {
            closeWith("tekrootd link failed: ${failure.message}")
        }
    }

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
        onClosed(reason)
    }

    override fun close() {
        closed.set(true)
        try {
            socket.close()
        } catch (failure: IOException) {
            // Nothing remains to release.
        }
        reader.cancel()
        val error = RpcException(ErrorCode.DISCONNECTED, "tekrootd link closed")
        for ((_, reply) in pending) {
            reply.completeExceptionally(error)
        }
        pending.clear()
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000L
        private const val FILE_TIMEOUT_MS = 60_000L
        private const val FORWARD_TIMEOUT_MS = 60_000L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val CONNECT_DEADLINE_MS = 10_000L
        private const val RETRY_MS = 200L

        fun helperRole(role: Int): Role = when (role) {
            RootdProtocol.HELPER_FILED -> Role.FILED
            RootdProtocol.HELPER_STORE -> Role.MDMSTORE
            RootdProtocol.HELPER_SERVICE -> Role.MDMSERVICE
            else -> throw RpcException(ErrorCode.PROTOCOL, "unknown helper role $role")
        }

        suspend fun connect(
            token: String,
            scope: CoroutineScope,
            onClosed: (String) -> Unit,
        ): RootdClient {
            val deadline = System.currentTimeMillis() + CONNECT_DEADLINE_MS
            var lastFailure: Exception? = null
            while (System.currentTimeMillis() < deadline) {
                val socket = LocalSocket()
                try {
                    // LocalSocket only creates its native implementation on first stream access or
                    // connect; setSoTimeout before that fails with "socket not created".
                    socket.inputStream
                    socket.soTimeout = CONNECT_TIMEOUT_MS
                    socket.connect(LocalSocketAddress("tekrootd", LocalSocketAddress.Namespace.ABSTRACT))
                    val input = DataInputStream(socket.inputStream)
                    val output = DataOutputStream(socket.outputStream)
                    RootdProtocol.writeHello(output, token, android.system.Os.getpid(), android.system.Os.getuid())
                    val frame = RootdProtocol.read(input)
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
                } catch (failure: Exception) {
                    lastFailure = failure
                    try {
                        socket.close()
                    } catch (closeFailure: IOException) {
                        // Nothing remains to release.
                    }
                    if (failure is RpcException &&
                        failure.code != ErrorCode.UNAVAILABLE &&
                        failure.code != ErrorCode.DISCONNECTED &&
                        failure.code != ErrorCode.TIMEOUT
                    ) {
                        throw failure
                    }
                }
                delay(RETRY_MS)
            }
            throw RpcException(
                ErrorCode.TIMEOUT,
                "could not connect to tekrootd: ${lastFailure?.message ?: "timed out"}",
                lastFailure,
            )
        }
    }
}
