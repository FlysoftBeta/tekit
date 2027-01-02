package app.tekit.client

import app.tekit.DaemonClient
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicyUpdate
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlinx.coroutines.delay

/** App RPCs scoped to the daemon binder that began a workflow. */
internal class DaemonSession(
    private val client: DaemonClient,
    val daemon: IDaemonService,
) {
    suspend fun <P, R> call(
        method: Method<P, R>,
        params: P,
        timeoutMs: Long = DaemonClient.TIMEOUT_MS,
    ): R = client.call(method, params, timeoutMs, expectedDaemon = daemon)

    /** Resends the desired state if an attach replaced the session that queued the write. */
    suspend fun pushPolicy(update: DevicePolicyUpdate) {
        repeat(MAX_HANDSHAKE_RETRIES) {
            try {
                pushPolicyOnce(update)
                return
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.DISCONNECTED) throw failure
                delay(HANDSHAKE_RETRY_DELAY_MS)
            }
        }
        pushPolicyOnce(update)
    }

    private suspend fun pushPolicyOnce(update: DevicePolicyUpdate) {
        try {
            call(Methods.SystemPolicyV2, update)
        } catch (failure: RpcException) {
            when {
                failure.canUseLegacyDevicePolicy() -> call(Methods.SystemPolicy, update.policy)
                update.managedApps != null && failure.rejectsManagedAppsField() ->
                    call(Methods.SystemPolicyV2, update.copy(managedApps = null))
                else -> throw failure
            }
        }
    }

    private fun RpcException.rejectsManagedAppsField(): Boolean =
        code == ErrorCode.BAD_REQUEST &&
            message.orEmpty().startsWith("invalid params for ${Methods.SystemPolicyV2.name}:") &&
            "unknown key 'managedApps'" in message.orEmpty()

    /** Waits briefly for the daemon to publish its App session after the provider returns. */
    suspend fun readStatus(): DaemonStatus {
        repeat(MAX_HANDSHAKE_RETRIES) {
            try {
                return readStatusOnce()
            } catch (failure: RpcException) {
                if (!failure.code.isAttachRace()) throw failure
                delay(HANDSHAKE_RETRY_DELAY_MS)
            }
        }
        return readStatusOnce()
    }

    private suspend fun readStatusOnce(): DaemonStatus {
        val hello = call(Methods.SystemHello, Unit)
        if (hello.protocolVersion != Endpoints.PROTOCOL_VERSION) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "daemon protocol ${hello.protocolVersion} does not match ${Endpoints.PROTOCOL_VERSION}",
            )
        }
        return call(Methods.SystemStatus, Unit)
    }

    private companion object {
        const val MAX_HANDSHAKE_RETRIES = 3
        const val HANDSHAKE_RETRY_DELAY_MS = 200L
    }
}

internal fun ErrorCode.isAttachRace(): Boolean =
    this == ErrorCode.PERMISSION_DENIED || this == ErrorCode.UNAVAILABLE

/** Peers that only accept the base policy may refuse an unknown name at the hydration gate. */
internal fun RpcException.canUseLegacyDevicePolicy(): Boolean =
    code == ErrorCode.UNKNOWN_METHOD ||
        (code == ErrorCode.UNAVAILABLE && (
            message == "${Methods.SystemPolicyV2.name} is not available while tekit-daemon is APP_READY" ||
                message == "${Methods.SystemPolicyV2.name} is not available while tekit-daemon is HYDRATING"
            ))
