package app.tekit.primary

import android.os.IBinder
import app.tekit.BuildConfig
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcError
import app.tekit.protocol.encodeJson
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals

private const val PRIMARY_UID = 1010001

internal class PrimaryDaemonFixture(val scope: CoroutineScope) {
    private val attachments = MutableStateFlow<Attachment?>(null)
    val ready = mutableListOf<Attachment>()
    var policy: DevicePolicy? = DevicePolicy(false, false, false, false, emptyList())
    var onReady: (Attachment) -> Unit = {}
    val session = PrimaryDaemonSession(
        scope,
        { policy },
        {
            ready += it
            onReady(it)
        },
        attachments,
        { receive ->
            object : IDaemonCallback.Default() {
                override fun onFrame(frame: String?) = receive(frame)
            }
        },
        appUid = PRIMARY_UID,
    )
    val observer = session.start()

    fun attach(daemon: FakeDaemon, generation: Long): Attachment =
        Attachment(daemon.service, generation).also { attachments.value = it }

    suspend fun attachReady(generation: Long): FakeDaemon {
        val daemon = FakeDaemon()
        val attachment = attach(daemon, generation)
        daemon.completeHandshake()
        session.state.first { it is PrimaryDaemonSession.State.Ready && it.session === attachment }
        return daemon
    }

    suspend fun startRecord(store: AppStateStore, onPublish: (AppState) -> Unit = {}): PrimaryState {
        var state = AppState()
        val record = PrimaryState(store, scope, { state }, { next, _ ->
            state = next
            onPublish(next)
        }) { error(it) }
        record.start {}
        check(record.awaitLoad() == null)
        return record
    }

    class FakeDaemon {
        val calls = Channel<Call>(Channel.UNLIMITED)
        var binderAlive = true
        private val binder = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isBinderAlive" -> binderAlive
                "linkToDeath" -> null
                "unlinkToDeath" -> true
                else -> error(method.name)
            }
        } as IBinder
        val service = object : IDaemonService.Default() {
            override fun asBinder(): IBinder = binder

            override fun call(name: String, paramsJson: String, callback: IDaemonCallback) {
                check(calls.trySend(Call(name, paramsJson, callback)).isSuccess)
            }
        }

        suspend fun next(method: Method<*, *>): Call =
            calls.receive().also { assertEquals(method.name, it.name) }

        suspend fun answerIdentity(daemonStatus: DaemonStatus = status()) {
            next(Methods.SystemHello).success(Methods.SystemHello, hello())
            next(Methods.SystemStatus).success(Methods.SystemStatus, daemonStatus)
        }

        suspend fun completeHandshake(daemonStatus: DaemonStatus = status()) {
            answerIdentity(daemonStatus)
            next(Methods.SystemPolicy).success(Methods.SystemPolicy, Unit)
            next(Methods.SystemPermissions).success(Methods.SystemPermissions, PermissionSnapshot(accessibility = true))
        }

        companion object {
            fun hello(version: String = BuildConfig.PRODUCT_VERSION) =
                HelloResult(version, 123, 1000, DaemonState.SERVING)

            fun status() = DaemonStatus(
                pid = 123,
                uid = 1000,
                state = DaemonState.SERVING,
                daemonVersion = BuildConfig.PRODUCT_VERSION,
                appUid = PRIMARY_UID,
                appConnected = true,
                cgroupDetached = true,
                lastError = null,
            )
        }
    }

    class Call(val name: String, val params: String, private val callback: IDaemonCallback) {
        fun <R> success(method: Method<*, R>, value: R) {
            callback.onFrame(FrameCodec.encode(Frame.Response(1, encodeJson(method.result, value))))
        }

        fun fail(code: ErrorCode) {
            callback.onFrame(FrameCodec.encode(Frame.Failure(1, RpcError(code, code.name))))
        }
    }
}
