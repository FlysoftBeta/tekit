package app.tekit.daemon.eng

import android.net.LocalSocket
import android.net.LocalSocketAddress
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Identity
import app.tekit.protocol.MdmApp
import app.tekit.protocol.PingResult
import app.tekit.protocol.PrivInfo
import app.tekit.protocol.ReadFileResult
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.WriteFileResult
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

internal data class PrivExit(val packageName: String, val pid: Int, val uid: Int, val exitCode: Int)

/** Modification time in milliseconds and file size of one MDM database. */
internal data class MdmFileStat(val mtimeMs: Long, val size: Long)

/** One established link to the static C cmdsrv. */
internal class NativeCmdSrv(
    private val socket: LocalSocket,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val scope: CoroutineScope,
    private val onPrivExit: (PrivExit) -> Unit,
    private val onClosed: (String) -> Unit,
    val pid: Int,
    val uid: Int,
    val context: String,
) : Closeable {
    private data class Reply(val frame: Frame)

    private val writeMutex = Mutex()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Reply>>()
    private val nextId = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val reader: Job = scope.launch(Dispatchers.IO) { readLoop() }

    suspend fun ping(): PingResult {
        val reader = request(NativeProtocol.CMD_PING)
        val pid = reader.u32()
        val uid = reader.u32()
        val context = reader.string()
        reader.requireEnd()
        return PingResult(Role.CMDSRV, pid, uid, 0, context)
    }

    suspend fun openPriv(packageName: String, uid: Int): PrivInfo {
        val reader = request(NativeProtocol.CMD_OPEN) {
            string(packageName)
            u32(uid)
        }
        val pid = reader.u32()
        val openedUid = reader.u32()
        reader.requireEnd()
        return PrivInfo(packageName, openedUid, pid)
    }

    suspend fun closePriv(packageName: String) {
        request(NativeProtocol.CMD_CLOSE) { string(packageName) }.requireEnd()
    }

    suspend fun whoami(packageName: String): Identity {
        val reader = forward(packageName, NativeProtocol.PRIV_WHOAMI)
        val uid = reader.u32()
        val gid = reader.u32()
        val pid = reader.u32()
        val context = reader.string()
        reader.requireEnd()
        return Identity(uid, gid, pid, context)
    }

    suspend fun writeFile(packageName: String, path: String, content: String): WriteFileResult {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val reader = forward(packageName, NativeProtocol.PRIV_WRITE_FILE) {
            string(path)
            blob(bytes)
        }
        val written = reader.u64()
        reader.requireEnd()
        return WriteFileResult(path, written)
    }

    suspend fun readFile(packageName: String, path: String): ReadFileResult {
        val reader = forward(packageName, NativeProtocol.PRIV_READ_FILE) { string(path) }
        val content = reader.blob().toString(Charsets.UTF_8)
        reader.requireEnd()
        return ReadFileResult(path, content)
    }

    suspend fun mdmUpsert(packageName: String, app: MdmApp): Long {
        val reader = forward(packageName, NativeProtocol.PRIV_MDM_UPSERT) {
            u32(app.appId)
            string(app.name)
            string(app.packageName)
            string(app.downloadUrl)
            u32(app.versionCode)
            string(app.versionName)
            u64(app.size)
            u32(app.rating)
            string(app.signature)
            string(app.md5)
        }
        val rowId = reader.u64()
        reader.requireEnd()
        return rowId
    }

    suspend fun mdmRemove(packageName: String, target: String): Int {
        val reader = forward(packageName, NativeProtocol.PRIV_MDM_REMOVE) { string(target) }
        val deleted = reader.u32()
        reader.requireEnd()
        return deleted
    }

    suspend fun mdmPackages(packageName: String): List<String> {
        val reader = forward(packageName, NativeProtocol.PRIV_MDM_PACKAGES)
        val count = reader.u32()
        val packages = buildList {
            repeat(count) { add(reader.string()) }
        }
        reader.requireEnd()
        return packages
    }

    suspend fun mdmMtime(packageName: String): MdmFileStat {
        val reader = forward(packageName, NativeProtocol.PRIV_MDM_MTIME)
        val mtimeMs = reader.u64()
        val size = reader.u64()
        reader.requireEnd()
        return MdmFileStat(mtimeMs, size)
    }

    suspend fun mdmRemote(packageName: String, app: app.tekit.protocol.MdmRemoteApp): Long {
        val reader = forward(packageName, NativeProtocol.PRIV_MDM_REMOTE) {
            u32(app.appId)
            string(app.name)
            string(app.packageName)
            string(app.iconUrl)
            string(app.downloadUrl)
            u64(app.size)
            u32(app.versionCode)
            string(app.versionName)
            u32(app.rating)
            u32(app.appType)
            u32(app.forceInstall)
            u32(app.forceInstallRank)
            u32(app.type)
        }
        val rowId = reader.u64()
        reader.requireEnd()
        return rowId
    }

    suspend fun mdmHideApp(packageName: String, target: String) {
        forward(packageName, NativeProtocol.PRIV_MDM_HIDE_APP) { string(target) }.requireEnd()
    }

    suspend fun setAssistant(component: String) {
        request(NativeProtocol.CMD_SET_ASSISTANT) { string(component) }.requireEnd()
    }

    suspend fun startRemoteDownload() {
        request(NativeProtocol.CMD_START_REMOTE_DOWNLOAD).requireEnd()
    }

    suspend fun shutdown() {
        request(NativeProtocol.CMD_SHUTDOWN).requireEnd()
    }

    private suspend fun forward(packageName: String, op: Int, body: NativeWriter.() -> Unit = {}): NativeReader {
        val payload = privPayload {
            u8(op)
            body()
        }
        val reader = request(NativeProtocol.CMD_FORWARD) {
            string(packageName)
            blob(payload)
        }
        return NativeReader(reader.blob())
    }

    private suspend fun request(op: Int, body: NativeWriter.() -> Unit = {}): NativeReader {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<Reply>()
        pending[id] = deferred
        try {
            writeMutex.withLock {
                try {
                    NativeProtocol.writeRequest(output, id, op, body)
                } catch (failure: IOException) {
                    throw RpcException(ErrorCode.DISCONNECTED, "could not write to cmdsrv: ${failure.message}", failure)
                }
            }
            val reply = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() }
                ?: throw RpcException(ErrorCode.TIMEOUT, "cmdsrv request timed out")
            if (reply.frame.type == NativeProtocol.ERROR) {
                throw errorFrom(reply.frame.reader)
            }
            if (reply.frame.type != NativeProtocol.RESPONSE) {
                throw RpcException(ErrorCode.PROTOCOL, "unexpected cmdsrv frame ${reply.frame.type}")
            }
            return reply.frame.reader
        } finally {
            pending.remove(id)
        }
    }

    private fun readLoop() {
        try {
            while (true) {
                val frame = NativeProtocol.read(input)
                when (frame.type) {
                    NativeProtocol.RESPONSE, NativeProtocol.ERROR -> {
                        val id = frame.reader.u32()
                        pending[id]?.complete(Reply(frame))
                    }
                    NativeProtocol.EVENT -> {
                        frame.reader.u32()
                        val event = frame.reader.u8()
                        val payload = NativeReader(frame.reader.blob())
                        if (event == NativeProtocol.EVENT_PRIV_EXIT) {
                            onPrivExit(
                                PrivExit(
                                    packageName = payload.string(),
                                    pid = payload.u32(),
                                    uid = payload.u32(),
                                    exitCode = payload.u32(),
                                ),
                            )
                        }
                    }
                    else -> throw RpcException(ErrorCode.PROTOCOL, "unexpected cmdsrv frame ${frame.type}")
                }
            }
        } catch (failure: EOFException) {
            closeWith("cmdsrv closed the link")
        } catch (failure: RpcException) {
            closeWith(failure.message ?: "cmdsrv protocol failure")
        } catch (failure: IOException) {
            closeWith("cmdsrv link failed: ${failure.message}")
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
        val error = RpcException(ErrorCode.DISCONNECTED, "cmdsrv link closed")
        for ((_, reply) in pending) {
            reply.completeExceptionally(error)
        }
        pending.clear()
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val CONNECT_DEADLINE_MS = 10_000L
        private const val RETRY_MS = 200L

        suspend fun connect(
            token: String,
            scope: CoroutineScope,
            onPrivExit: (PrivExit) -> Unit,
            onClosed: (String) -> Unit,
        ): NativeCmdSrv {
            val deadline = System.currentTimeMillis() + CONNECT_DEADLINE_MS
            var lastFailure: Exception? = null
            while (System.currentTimeMillis() < deadline) {
                val socket = LocalSocket()
                try {
                    socket.inputStream
                    socket.soTimeout = CONNECT_TIMEOUT_MS
                    socket.connect(LocalSocketAddress("tekit-cmdsrv", LocalSocketAddress.Namespace.ABSTRACT))
                    val input = DataInputStream(socket.inputStream)
                    val output = DataOutputStream(socket.outputStream)
                    NativeProtocol.writeHandshake(output, token, android.system.Os.getpid(), android.system.Os.getuid())
                    val frame = NativeProtocol.read(input)
                    if (frame.type == NativeProtocol.ERROR) {
                        frame.reader.u32()
                        throw errorFrom(frame.reader)
                    }
                    if (frame.type != NativeProtocol.HELLO_ACK) {
                        throw RpcException(ErrorCode.PROTOCOL, "expected hello_ack, got ${frame.type}")
                    }
                    val pid = frame.reader.u32()
                    val uid = frame.reader.u32()
                    val context = frame.reader.string()
                    frame.reader.requireEnd()
                    socket.soTimeout = 0
                    return NativeCmdSrv(socket, input, output, scope, onPrivExit, onClosed, pid, uid, context)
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
                "could not connect to cmdsrv: ${lastFailure?.message ?: "timed out"}",
                lastFailure,
            )
        }
    }
}
