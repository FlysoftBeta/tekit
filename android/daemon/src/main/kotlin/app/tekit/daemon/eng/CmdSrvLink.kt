package app.tekit.daemon.eng

import app.tekit.protocol.PrivInfo
import app.tekit.protocol.RpcException
import app.tekit.protocol.Role
import app.tekit.protocol.PingResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Identity
import app.tekit.protocol.MdmApp
import app.tekit.protocol.ReadFileResult
import app.tekit.protocol.WriteFileResult
import app.tekit.protocol.NodeState
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class CmdSrvLink(
    private val scope: CoroutineScope,
    private val supervisor: Supervisor,
    private val launcher: CmdSrvLauncher,
) {
    private sealed interface State {
        data object Offline : State
        data class Starting(val result: Deferred<NativeCmdSrv>) : State
        data class Online(val client: NativeCmdSrv) : State
        data class Stopping(val client: NativeCmdSrv) : State
    }

    private val mutex = Mutex()
    private val random = SecureRandom()
    private var state: State = State.Offline

    suspend fun ensureOnline(): NativeCmdSrv {
        val result = mutex.withLock {
            when (val current = state) {
                is State.Online -> return current.client
                is State.Starting -> current.result
                is State.Stopping -> throw RpcException(ErrorCode.UNAVAILABLE, "cmdsrv is stopping")
                State.Offline -> {
                    supervisor.cmdSrv(NodeState.STARTING)
                    scope.async(Dispatchers.IO) { startPeer() }.also { state = State.Starting(it) }
                }
            }
        }
        val client = try {
            result.await()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            mutex.withLock {
                state = State.Offline
                supervisor.cmdSrv(NodeState.FAILED, detail = failure.message)
            }
            throw failure
        }
        mutex.withLock {
            if (state is State.Starting) {
                state = State.Online(client)
                supervisor.cmdSrv(NodeState.ONLINE, client.pid, client.uid)
            }
        }
        return client
    }

    suspend fun openPriv(packageName: String, uid: Int): PrivInfo {
        val info = ensureOnline().openPriv(packageName, uid)
        supervisor.privOnline(packageName, info.uid, info.pid)
        return info
    }

    suspend fun closePriv(packageName: String) {
        ensureOnline().closePriv(packageName)
        supervisor.privExited(packageName)
    }

    suspend fun whoami(packageName: String): Identity = ensureOnline().whoami(packageName)

    suspend fun writeFile(packageName: String, path: String, content: String): WriteFileResult =
        ensureOnline().writeFile(packageName, path, content)

    suspend fun readFile(packageName: String, path: String): ReadFileResult =
        ensureOnline().readFile(packageName, path)

    suspend fun upsertMdm(packageName: String, uid: Int, app: MdmApp): Long {
        openPriv(packageName, uid)
        return ensureOnline().mdmUpsert(packageName, app)
    }

    suspend fun removeMdm(packageName: String, uid: Int, target: String): Int {
        openPriv(packageName, uid)
        return ensureOnline().mdmRemove(packageName, target)
    }

    suspend fun listMdmPackages(packageName: String, uid: Int): List<String> {
        openPriv(packageName, uid)
        return ensureOnline().mdmPackages(packageName)
    }

    suspend fun mtimeMdm(packageName: String, uid: Int): MdmFileStat {
        openPriv(packageName, uid)
        return ensureOnline().mdmMtime(packageName)
    }

    suspend fun remoteMdm(packageName: String, uid: Int, app: app.tekit.protocol.MdmRemoteApp): Long {
        openPriv(packageName, uid)
        return ensureOnline().mdmRemote(packageName, app)
    }

    suspend fun hideMdmApp(packageName: String, uid: Int, target: String) {
        openPriv(packageName, uid)
        ensureOnline().mdmHideApp(packageName, target)
    }

    suspend fun setAssistant(component: String) {
        ensureOnline().setAssistant(component)
    }

    suspend fun startRemoteDownload() {
        ensureOnline().startRemoteDownload()
    }

    suspend fun ping(): PingResult = ensureOnline().ping()

    suspend fun pingPriv(packageName: String): PingResult {
        val identity = ensureOnline().whoami(packageName)
        return PingResult(Role.CMDSRV_PRIV, identity.pid, identity.uid, 0, identity.context)
    }

    suspend fun stop() {
        val client = mutex.withLock {
            val online = state as? State.Online ?: return
            state = State.Stopping(online.client)
            supervisor.cmdSrv(NodeState.STOPPING)
            online.client
        }
        try {
            client.shutdown()
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.DISCONNECTED) throw failure
        } finally {
            client.close()
            mutex.withLock {
                state = State.Offline
                supervisor.clearPrivs()
                supervisor.cmdSrv(NodeState.OFFLINE)
            }
        }
    }

    private suspend fun startPeer(): NativeCmdSrv {
        val token = ByteArray(16).also(random::nextBytes).toHexString()
        launcher.launch(token)
        return NativeCmdSrv.connect(
            token = token,
            scope = scope,
            onPrivExit = { event ->
                supervisor.privExited(event.packageName)
            },
            onClosed = { reason ->
                scope.launch { peerClosed(reason) }
            },
        )
    }

    private suspend fun peerClosed(reason: String) {
        mutex.withLock {
            val current = state
            if (current is State.Stopping) {
                state = State.Offline
                supervisor.clearPrivs()
                supervisor.cmdSrv(NodeState.OFFLINE)
                return
            }
            if (current !is State.Online) return
            state = State.Offline
            supervisor.clearPrivs()
            supervisor.cmdSrv(NodeState.FAILED, detail = reason)
        }
    }
}
