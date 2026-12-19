package app.tekit.daemon.system

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.VpnRestoreFailure
import app.tekit.protocol.VpnRestoreResult

/** Compatibility response for clients that still request VPN policy changes through the daemon. */
internal fun registerVpnRestore(handlers: Handlers) = with(handlers) {
    on(Methods.VpnRestore) {
        VpnRestoreResult(
            failures = listOf(
                VpnRestoreFailure(
                    RpcError(ErrorCode.UNAVAILABLE, "VPN policy is managed through Android"),
                ),
            ),
        )
    }
}
