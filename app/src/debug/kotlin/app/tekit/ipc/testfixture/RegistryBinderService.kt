package app.tekit.ipc.testfixture

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import app.tekit.BuildConfig
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

internal object RegistryHandshakeFixture {
    val policy = DevicePolicy(
        usbDebugging = false,
        allowDocumentsUi = true,
        allowBluetooth = false,
        autoActivation = false,
        alwaysRunApps = emptyList(),
    )
    val permissions = PermissionSnapshot(accessibility = false)
    // The trace read uses the same ordered oneway Binder channel as the handshake.
    val calls = Method("fixture.calls", Unit.serializer(), ListSerializer(String.serializer()))
    val mismatchedVersionCode = BuildConfig.VERSION_CODE + 1
}

abstract class RegistryBinderService(
    private val processSuffix: String,
    private val statusVersionCode: Int,
) : Service() {
    override fun onBind(intent: Intent): IBinder = HandshakeBinder(statusVersionCode)

    override fun onUnbind(intent: Intent): Boolean {
        // End the fixture process so the remote token reports real Binder death.
        if (Application.getProcessName() == "$packageName$processSuffix") {
            Process.killProcess(Process.myPid())
        }
        return false
    }

    private class HandshakeBinder(statusVersionCode: Int) : IDaemonService.Stub() {
        private val calls = mutableListOf<String>()
        private val handlers = Handlers { method, failure ->
            Log.e("RegistryBinderService", "Fixture call failed for $method", failure)
        }.apply {
            on(Methods.SystemHello) {
                HelloResult(BuildConfig.VERSION_CODE, Process.myPid(), Process.myUid(), DaemonState.SERVING)
            }
            on(Methods.SystemStatus) {
                DaemonStatus(
                    pid = Process.myPid(),
                    uid = Process.myUid(),
                    state = DaemonState.SERVING,
                    daemonVersionCode = statusVersionCode,
                    appUid = Binder.getCallingUid(),
                    appConnected = true,
                    cgroupDetached = false,
                    lastError = null,
                )
            }
            on(Methods.SystemPolicy) { policy ->
                if (policy != RegistryHandshakeFixture.policy) {
                    throw RpcException(ErrorCode.BAD_REQUEST, "Unexpected policy for the handshake fixture")
                }
            }
            on(Methods.SystemPermissions) { RegistryHandshakeFixture.permissions }
            on(Methods.SystemRepair) { PermissionSnapshot(accessibility = true) }
            on(RegistryHandshakeFixture.calls) { synchronized(calls) { calls.toList() } }
        }

        override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
            if (method != RegistryHandshakeFixture.calls.name) synchronized(calls) { calls += method }
            val response = try {
                val params = WireJson.json.parseToJsonElement(paramsJson)
                runBlocking { handlers.dispatch(0, method, params) }
            } catch (failure: SerializationException) {
                Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "Malformed fixture request: ${failure.message}"))
            }
            callback.onFrame(FrameCodec.encode(response))
        }

        override fun callWithFile(
            method: String?, paramsJson: String?, file: ParcelFileDescriptor?, callback: IDaemonCallback?,
        ) = reject(callback, file)

        override fun callWithFiles(
            method: String?, paramsJson: String?, files: Array<out ParcelFileDescriptor?>?, callback: IDaemonCallback?,
        ) = reject(callback, *files.orEmpty())

        override fun openTaskSnapshot(taskId: Int, snapshot: Array<out ParcelFileDescriptor?>?): String = unsupported

        override fun startLogStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) = reject(callback, sink)

        override fun startDmesgStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) = reject(callback, sink)

        override fun startLogcatDump(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) = reject(callback, sink)

        private fun reject(callback: IDaemonCallback?, vararg files: ParcelFileDescriptor?) {
            files.forEach { it?.close() }
            callback?.onFrame(unsupported)
        }

        private val unsupported = FrameCodec.encode(
            Frame.Failure(0, RpcError(ErrorCode.UNKNOWN_METHOD, "The fixture only serves handshake calls")),
        )
    }
}

class FirstRegistryBinderService : RegistryBinderService(":registry_binder_first", BuildConfig.VERSION_CODE)

class SecondRegistryBinderService :
    RegistryBinderService(":registry_binder_second", RegistryHandshakeFixture.mismatchedVersionCode)
