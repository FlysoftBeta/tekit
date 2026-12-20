package app.tekit.sharing.testfixture

import android.content.Context
import android.system.OsConstants.IPPROTO_TCP
import android.util.Log
import app.tekit.vpn.COMPANION_TUN_INBOUND
import app.tekit.vpn.ConnectionOwners
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

internal val VPN_OWNER_SMOKE_ADDRESS: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
internal const val VPN_OWNER_SMOKE_TIMEOUT_MS = 5_000

internal enum class VpnOwnerSmokeResult {
    PASSED,
    PRIMARY_OWNER_MISSING,
    PRIMARY_OWNER_VISIBLE_TO_COMPANION,
    COMPANION_OWNER_VISIBLE_TO_PRIMARY,
    COMPANION_OWNER_MISSING,
    LOOKUP_FAILED,
}

internal fun serveVpnOwnerSmoke(context: Context, listener: ServerSocket) {
    try {
        listener.use { server ->
            server.soTimeout = VPN_OWNER_SMOKE_TIMEOUT_MS
            server.accept().use { socket ->
                val result = try {
                    checkOwners(context, socket)
                } catch (_: Exception) {
                    VpnOwnerSmokeResult.LOOKUP_FAILED
                }
                socket.getOutputStream().write(result.ordinal)
            }
        }
    } catch (failure: IOException) {
        Log.w("tekit-vpn-smoke", "Owner probe socket failed (${failure.javaClass.simpleName})")
    }
}

private fun checkOwners(context: Context, socket: Socket): VpnOwnerSmokeResult {
    val primary = socket.localSocketAddress as InetSocketAddress
    val companion = socket.remoteSocketAddress as InetSocketAddress
    val owners = ConnectionOwners(context)
    try {
        return when {
            owners.resolve(IPPROTO_TCP, primary, companion, null) != context.packageName ->
                VpnOwnerSmokeResult.PRIMARY_OWNER_MISSING
            owners.resolve(IPPROTO_TCP, primary, companion, COMPANION_TUN_INBOUND) != null ->
                VpnOwnerSmokeResult.PRIMARY_OWNER_VISIBLE_TO_COMPANION
            owners.resolve(IPPROTO_TCP, companion, primary, null) != null ->
                VpnOwnerSmokeResult.COMPANION_OWNER_VISIBLE_TO_PRIMARY
            owners.resolve(IPPROTO_TCP, companion, primary, COMPANION_TUN_INBOUND) != context.packageName ->
                VpnOwnerSmokeResult.COMPANION_OWNER_MISSING
            else -> VpnOwnerSmokeResult.PASSED
        }
    } finally {
        owners.close()
    }
}
