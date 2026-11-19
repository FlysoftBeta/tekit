package app.tekit.daemon.cmdsrv

import android.util.Log
import app.tekit.daemon.common.AppProcess
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.closeWithLog
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.Handlers
import app.tekit.protocol.Handshake
import app.tekit.protocol.Methods
import app.tekit.protocol.PrivInfo
import app.tekit.protocol.PrivState
import app.tekit.protocol.PrivStateEvent
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.StreamTransport
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

internal class PrivManager(
    private val scope: CoroutineScope,
    private val emit: (PrivStateEvent) -> Unit,
) {
    private enum class Lifecycle { ACTIVE, CLOSING }

    private val mutex = Mutex()
    private val entries = mutableMapOf<String, PrivProcess>()
    private var lifecycle = Lifecycle.ACTIVE

    suspend fun open(packageName: String): PrivInfo {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val uid = Framework.call("package manager query failed") {
            Framework.packageUid(packageName, USER_ID)
        }
        if (uid < 10_000) {
            throw RpcException(ErrorCode.BAD_REQUEST, "$packageName does not run as an application UID")
        }
        val result = mutex.withLock {
            if (lifecycle == Lifecycle.CLOSING) {
                throw RpcException(ErrorCode.UNAVAILABLE, "cmdsrv is closing")
            }
            when (val state = entries[packageName]?.state) {
                is PrivProcess.Online -> {
                    if (state.uid != uid) {
                        throw RpcException(ErrorCode.BAD_REQUEST, "cmdsrvpriv for $packageName uses UID ${state.uid}")
                    }
                    return PrivInfo(packageName, state.uid, state.pid)
                }
                is PrivProcess.Starting -> state.result
                PrivProcess.Closing -> throw RpcException(ErrorCode.UNAVAILABLE, "cmdsrvpriv for $packageName is closing")
                null -> beginStart(packageName, uid)
            }
        }
        return result.await()
    }

    suspend fun close(packageName: String) {
        val entry = mutex.withLock {
            entries[packageName]?.also { it.state = PrivProcess.Closing }
        } ?: return
        close(entry)
    }

    suspend fun closeAll() = coroutineScope {
        val closing = mutex.withLock {
            lifecycle = Lifecycle.CLOSING
            entries.values.onEach { it.state = PrivProcess.Closing }.toList()
        }
        for (entry in closing) launch { close(entry) }
    }

    suspend fun forward(packageName: String, method: String, params: JsonElement): JsonElement {
        val peer = mutex.withLock { (entries[packageName]?.state as? PrivProcess.Online)?.peer }
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "no cmdsrvpriv for $packageName")
        return peer.callRaw(method, params)
    }

    suspend fun list(): List<PrivInfo> = mutex.withLock {
        entries.mapNotNull { (packageName, entry) ->
            val online = entry.state as? PrivProcess.Online ?: return@mapNotNull null
            PrivInfo(packageName, online.uid, online.pid)
        }
    }

    private fun beginStart(packageName: String, uid: Int): Deferred<PrivInfo> {
        val result = CompletableDeferred<PrivInfo>()
        val entry = PrivProcess(packageName, uid, scope, result)
        entries[packageName] = entry
        emit(PrivStateEvent(packageName, uid, PrivState.STARTING, null, null))
        scope.launch(Dispatchers.IO) { start(entry, result) }
        return result
    }

    private suspend fun start(entry: PrivProcess, result: CompletableDeferred<PrivInfo>) {
        var transport: FrameTransport? = null
        val online = try {
            val process = entry.startProcess()
            pumpStderr(entry.packageName, process)
            val link = processTransport(process)
            transport = link
            val ack = Handshake.initiate(link, DaemonEnv.hello(Role.CMDSRV, null), Role.CMDSRV_PRIV)
            if (ack.uid != entry.uid) {
                throw RpcException(ErrorCode.PERMISSION_DENIED, "cmdsrvpriv reported UID ${ack.uid}, expected ${entry.uid}")
            }
            val handlers = Handlers().apply {
                on(Methods.Ping) { DaemonEnv.ping(Role.CMDSRV) }
            }
            val peer = RpcPeer("priv:${entry.packageName}", link, handlers, {}, scope)
            mutex.withLock {
                if (entry.state == PrivProcess.Closing) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "cmdsrvpriv for ${entry.packageName} is closing")
                }
                PrivProcess.Online(peer, process, entry.uid, ack.pid).also {
                    entry.state = it
                    emit(PrivStateEvent(entry.packageName, entry.uid, PrivState.ONLINE, ack.pid, null))
                }
            }
        } catch (failure: Throwable) {
            entry.release()
            transport?.let { closeWithLog("${entry.packageName} transport", tag, it::close) }
            finish(entry, null, null)
            result.completeExceptionally(failure)
            return
        }
        online.peer.start()
        scope.launch(Dispatchers.IO) { watch(entry, online) }
        result.complete(PrivInfo(entry.packageName, online.uid, online.pid))
    }

    private suspend fun watch(entry: PrivProcess, online: PrivProcess.Online) {
        val exitCode = online.process.waitFor()
        entry.release()
        online.peer.close()
        finish(entry, online.pid, exitCode)
    }

    private suspend fun finish(entry: PrivProcess, pid: Int?, exitCode: Int?) = mutex.withLock {
        entries.remove(entry.packageName)
        emit(PrivStateEvent(entry.packageName, entry.uid, PrivState.EXITED, pid, exitCode))
        entry.finished.complete(Unit)
    }

    private suspend fun close(entry: PrivProcess) {
        entry.release()
        entry.finished.await()
    }

    private class PrivProcess(
        val packageName: String,
        val uid: Int,
        scope: CoroutineScope,
        result: Deferred<PrivInfo>,
    ) {
        sealed interface State
        data class Starting(val result: Deferred<PrivInfo>) : State
        data class Online(val peer: RpcPeer, val process: Process, val uid: Int, val pid: Int) : State
        data object Closing : State

        var state: State = Starting(result)
        val finished = CompletableDeferred<Unit>()
        private val processReady = CompletableDeferred<Process?>()
        private val releaseTask = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val process = processReady.await() ?: return@async
            coroutineScope {
                // Closing a pipe can wait for an in-flight write. Keep the kill deadline independent.
                launch { closeWithLog("$packageName stdin", tag) { process.outputStream.close() } }
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor()
                }
            }
        }

        fun startProcess(): Process {
            val process = try {
                ProcessBuilder(
                    AppProcess.command(
                        Endpoints.PRIV_MAIN,
                        "tekit-priv:$packageName",
                        listOf("--package", packageName, "--uid", uid.toString()),
                    ),
                ).start()
            } catch (failure: Throwable) {
                processReady.complete(null)
                if (failure is IOException) {
                    throw RpcException(ErrorCode.IO_ERROR, "could not start cmdsrvpriv for $packageName", failure)
                }
                throw failure
            }
            processReady.complete(process)
            return process
        }

        suspend fun release() {
            releaseTask.await()
        }
    }

    private companion object {
        const val USER_ID = 0
        val tag = DaemonEnv.tag(Role.CMDSRV)

        fun processTransport(process: Process): FrameTransport {
            val input = process.inputStream
            val output = process.outputStream
            return StreamTransport(input, output, Closeable { input.use { output.close() } })
        }

        fun pumpStderr(packageName: String, process: Process) {
            thread(isDaemon = true, name = "priv:$packageName:stderr") {
                try {
                    process.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { Log.i(tag, "priv:$packageName: $it") }
                    }
                } catch (failure: IOException) {
                    Log.d(tag, "Could not read $packageName stderr", failure)
                }
            }
        }
    }
}
