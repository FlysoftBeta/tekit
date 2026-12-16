package app.tekit

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** Decisions of the daemon handshake steps. */
internal object HandshakeSteps {
    /**
     * Whether the handshake pushes the DevicePolicy and reads the permission snapshot. The Primary
     * session owns the product state; the Companion session publishes only its connection state.
     */
    fun pushesPolicyAndPermissions(role: RuntimeRole): Boolean = role == RuntimeRole.PRIMARY

    /**
     * The failure message for one handshake step, or null when the daemon does not implement the
     * method. A daemon without `system.policy` or `system.permissions` keeps its connected state.
     */
    fun failureMessage(error: RpcException, prefix: String): String? =
        if (error.code == ErrorCode.UNKNOWN_METHOD) null else "$prefix：${error.describe()}"
}
