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
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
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
    const val COMPANION_SETUP_ACTION = "app.tekit.ipc.testfixture.COMPANION_SETUP"
    val policy = DevicePolicy(
        usbDebugging = false,
        allowDocumentsUi = true,
        allowBluetooth = false,
        autoActivation = false,
        alwaysRunApps = emptyList(),
    )
    val permissions = PermissionSnapshot(accessibility = false)
    // The trace read uses the same ordered oneway Binder channel as the fixture calls.
    val calls = Method("fixture.calls", Unit.serializer(), ListSerializer(String.serializer()))
    val mismatchedVersion = "${BuildConfig.PRODUCT_VERSION}-fixture"
}

abstract class RegistryBinderService(
    private val processSuffix: String,
    private val statusVersion: String,
    private val supportsCompanionSetup: Boolean = false,
) : Service() {
    override fun onBind(intent: Intent): IBinder = FixtureBinder(
        statusVersion,
        supportsCompanionSetup && intent.action == RegistryHandshakeFixture.COMPANION_SETUP_ACTION,
    )

    override fun onUnbind(intent: Intent): Boolean {
        // End the fixture process so the remote token reports real Binder death.
        if (Application.getProcessName() == "$packageName$processSuffix") {
            Process.killProcess(Process.myPid())
        }
        return false
    }

    private class FixtureBinder(statusVersion: String, simulateCompanionSetup: Boolean) : IDaemonService.Stub() {
        private val calls = mutableListOf<String>()
        private val handlers = Handlers { method, failure ->
            Log.e("RegistryBinderService", "Fixture call failed for $method", failure)
        }.apply {
            on(Methods.SystemHello) {
                HelloResult(BuildConfig.PRODUCT_VERSION, Process.myPid(), Process.myUid(), DaemonState.SERVING)
            }
            on(Methods.SystemStatus) {
                DaemonStatus(
                    pid = Process.myPid(),
                    uid = Process.myUid(),
                    state = DaemonState.SERVING,
                    daemonVersion = statusVersion,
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
            if (simulateCompanionSetup) {
                on(Methods.CompanionSetup) {
                    val firstAttempt = synchronized(calls) { calls.count { it == Methods.CompanionSetup.name } == 1 }
                    val failures = if (firstAttempt) {
                        listOf(
                            CompanionSetupFailure(RpcError(ErrorCode.UNAVAILABLE, "fixture prerequisite unavailable")),
                            CompanionSetupFailure(RpcError(ErrorCode.IO_ERROR, "fixture write failed")),
                        )
                    } else {
                        emptyList()
                    }
                    CompanionSetupResult(failures)
                }
            }
            on(RegistryHandshakeFixture.calls) { synchronized(calls) { calls.toList() } }
        }

        override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
            if (method != RegistryHandshakeFixture.calls.name) recordCall(method)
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
        ) = reject("callWithFile($method)", callback, file)

        override fun callWithFiles(
            method: String?, paramsJson: String?, files: Array<out ParcelFileDescriptor?>?, callback: IDaemonCallback?,
        ) = reject("callWithFiles($method)", callback, *files.orEmpty())

        override fun openTaskSnapshot(taskId: Int, snapshot: Array<out ParcelFileDescriptor?>?): String {
            recordCall("openTaskSnapshot")
            return unsupported
        }

        override fun startLogStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) =
            reject("startLogStream", callback, sink)

        override fun startDmesgStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) =
            reject("startDmesgStream", callback, sink)

        override fun startLogcatDump(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) =
            reject("startLogcatDump", callback, sink)

        private fun recordCall(method: String) = synchronized(calls) { calls += method }

        private fun reject(method: String, callback: IDaemonCallback?, vararg files: ParcelFileDescriptor?) {
            recordCall(method)
            files.forEach { it?.close() }
            callback?.onFrame(unsupported)
        }

        private val unsupported = FrameCodec.encode(
            Frame.Failure(0, RpcError(ErrorCode.UNKNOWN_METHOD, "Unsupported registry fixture transaction")),
        )
    }
}

class FirstRegistryBinderService : RegistryBinderService(
    ":registry_binder_first",
    BuildConfig.PRODUCT_VERSION,
    supportsCompanionSetup = true,
)

class SecondRegistryBinderService :
    RegistryBinderService(":registry_binder_second", RegistryHandshakeFixture.mismatchedVersion)
