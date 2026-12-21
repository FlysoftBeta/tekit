package app.tekit.sharing

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import app.tekit.BuildConfig
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcError
import app.tekit.protocol.encodeJson
import java.io.Closeable

/** A local Daemon fixture that goes through Primary's real Binder attachment and handshake. */
internal open class SmokeDaemon : IDaemonService.Default(), Closeable {
    private val binder = SmokeBinder()
    private val uid = Process.myUid()
    private val pid = Process.myPid()

    override fun asBinder(): IBinder = binder

    override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
        when (method) {
            Methods.SystemHello.name -> reply(callback, Methods.SystemHello,
                HelloResult(BuildConfig.PRODUCT_VERSION, pid, uid, DaemonState.SERVING))
            Methods.SystemStatus.name -> reply(callback, Methods.SystemStatus,
                DaemonStatus(pid, uid, DaemonState.SERVING, BuildConfig.PRODUCT_VERSION, uid,
                    appConnected = true, cgroupDetached = false, lastError = null))
            Methods.SystemPolicy.name -> reply(callback, Methods.SystemPolicy, Unit)
            Methods.SystemPermissions.name -> reply(callback, Methods.SystemPermissions,
                PermissionSnapshot(accessibility = true))
            Methods.TasksRecent.name -> reply(callback, Methods.TasksRecent, RecentTasks(emptyList()))
            Methods.UsageForeground.name -> reply(callback, Methods.UsageForeground,
                ForegroundSwitches(System.currentTimeMillis(), emptyList()))
            else -> callback.onFrame(FrameCodec.encode(Frame.Failure(1,
                RpcError(ErrorCode.UNAVAILABLE, "Unsupported smoke fixture RPC: $method"))))
        }
    }

    fun disconnect() = binder.disconnect()

    override fun close() = disconnect()

    /** Delivers local Binder death to release the real registry attachment and any pending RPC. */
    private class SmokeBinder : Binder() {
        private val recipients = mutableSetOf<IBinder.DeathRecipient>()
        @Volatile private var alive = true

        override fun isBinderAlive(): Boolean = alive

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            synchronized(recipients) {
                if (!alive) throw DeadObjectException()
                recipients.add(recipient)
            }
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            synchronized(recipients) { recipients.remove(recipient) }

        fun disconnect() {
            val registered = synchronized(recipients) {
                alive = false
                recipients.toList().also { recipients.clear() }
            }
            registered.forEach { it.binderDied() }
        }
    }

    companion object {
        fun <R> reply(callback: IDaemonCallback, method: Method<*, R>, result: R) {
            callback.onFrame(FrameCodec.encode(Frame.Response(1, encodeJson(method.result, result))))
        }
    }
}
