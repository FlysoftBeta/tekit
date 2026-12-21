package app.tekit.ipc.testfixture

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import app.tekit.BuildConfig
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.daemon.RegistryFixtureDispatcher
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
import java.io.IOException
import kotlinx.coroutines.runBlocking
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
    val detachPrimary = Method("fixture.detachPrimary", Unit.serializer(), Unit.serializer())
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
        @Volatile private var primaryConnected = true
        private val handlers = Handlers { method, failure ->
            Log.e("RegistryBinderService", "Fixture call failed for $method", failure)
        }.apply {
            on(Methods.SystemHello) {
                HelloResult(BuildConfig.PRODUCT_VERSION, Process.myPid(), Process.myUid(), DaemonState.SERVING)
            }
            on(Methods.SystemStatus) {
                val connected = primaryConnected
                DaemonStatus(
                    pid = Process.myPid(),
                    uid = Process.myUid(),
                    state = DaemonState.SERVING,
                    daemonVersion = statusVersion,
                    appUid = if (connected) Process.myUid() else -1,
                    appConnected = connected,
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
                    val attempt = synchronized(calls) { calls.count { it == Methods.CompanionSetup.name } }
                    when (attempt) {
                        1 -> CompanionSetupResult(
                            failures = listOf(
                                CompanionSetupFailure(RpcError(ErrorCode.UNAVAILABLE, "fixture prerequisite unavailable")),
                                CompanionSetupFailure(RpcError(ErrorCode.IO_ERROR, "fixture write failed")),
                            ),
                        )
                        2 -> CompanionSetupResult(
                            failures = listOf(
                                CompanionSetupFailure(RpcError(ErrorCode.IO_ERROR, "fixture post-install write failed")),
                            ),
                            installationConfirmed = true,
                        )
                        else -> CompanionSetupResult(emptyList())
                    }
                }
            }
            on(RegistryHandshakeFixture.calls) { synchronized(calls) { calls.toList() } }
            on(RegistryHandshakeFixture.detachPrimary) { primaryConnected = false }
        }
        private val dispatcher = RegistryFixtureDispatcher(handlers)

        override fun call(method: String?, paramsJson: String?, callback: IDaemonCallback?) {
            val callerUid = Binder.getCallingUid()
            if (method != RegistryHandshakeFixture.calls.name) recordCall(method.toString())
            submit(callerUid, method, paramsJson, callback)
        }

        override fun callWithFile(
            method: String?, paramsJson: String?, file: ParcelFileDescriptor?, callback: IDaemonCallback?,
        ) {
            val callerUid = Binder.getCallingUid()
            recordCall("callWithFile($method)")
            submit(callerUid, method, paramsJson, callback, listOfNotNull(file), requiresFile = true)
        }

        override fun callWithFiles(
            method: String?, paramsJson: String?, files: Array<out ParcelFileDescriptor?>?, callback: IDaemonCallback?,
        ) {
            val callerUid = Binder.getCallingUid()
            recordCall("callWithFiles($method)")
            val present = files?.filterNotNull().orEmpty()
            val descriptors = if (files != null && present.size != files.size) {
                present.forEach(::closeFd)
                emptyList()
            } else {
                present
            }
            submit(callerUid, method, paramsJson, callback, descriptors, requiresFile = true)
        }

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

        private fun submit(
            callerUid: Int,
            method: String?,
            paramsJson: String?,
            callback: IDaemonCallback?,
            files: List<ParcelFileDescriptor> = emptyList(),
            requiresFile: Boolean = false,
        ) {
            val frame = try {
                if (callback == null) return
                // Finish within this Binder transaction to preserve the ordered fixture trace.
                runBlocking { dispatcher.dispatch(callerUid, method, paramsJson, files, requiresFile) }
            } finally {
                files.forEach(::closeFd)
            }
            reply(callback, FrameCodec.encode(frame))
        }

        private fun reject(method: String, callback: IDaemonCallback?, file: ParcelFileDescriptor?) {
            recordCall(method)
            file?.let(::closeFd)
            if (callback != null) reply(callback, unsupported)
        }

        private fun reply(callback: IDaemonCallback, frame: String) {
            try {
                callback.onFrame(frame)
            } catch (failure: RemoteException) {
                Log.w("RegistryBinderService", "Could not deliver fixture reply", failure)
            }
        }

        private fun closeFd(file: ParcelFileDescriptor) {
            try {
                file.close()
            } catch (failure: IOException) {
                Log.w("RegistryBinderService", "Could not close fixture descriptor", failure)
            }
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
