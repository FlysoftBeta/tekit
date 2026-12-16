package app.tekit.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.util.Log
import app.tekit.mihomo.ConnectionOwnerResolver
import java.net.InetSocketAddress

/**
 * Resolves the app behind a VPN connection for mihomo's PROCESS-NAME rules: Android 9 reads the
 * owner uid from `/proc/net`, later releases ask ConnectivityManager. The uid is then named after
 * its package, or after its `sharedUserId` when several packages share it.
 *
 * mihomo serves two TUN inbounds: `DEFAULT-TUN` for the Managed user and [COMPANION_TUN_INBOUND] for
 * the Companion main user. A connection on `DEFAULT-TUN` or any other inbound resolves its owner in
 * the current user. A connection on [COMPANION_TUN_INBOUND] is resolved by the [CompanionOwnerBridge]
 * the Companion App installs: the Companion bridge provider runs the resolution in the main user,
 * and the daemon carries the name back to the Managed core. Without an installed bridge, or with a
 * null bridge answer, the owner stays unknown. The daemon and App sides of that lookup live outside
 * this module.
 *
 * The uid table is cached and dropped whenever a package is added, removed or replaced, because a
 * reinstall may give a package a different uid. [close] is the single release point.
 */
class ConnectionOwners(private val context: Context) : ConnectionOwnerResolver {
    private val lock = Any()
    private var names: Map<Int, String>? = null
    private var registered = false
    private val routing = ConnectionOwnerRouting(
        local = { protocol, source, target -> resolveInUser(protocol, source, target) },
    )

    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            synchronized(lock) { names = null }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(packageChanges, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(packageChanges, filter)
        }
        registered = true
    }

    /**
     * Resolves the owner in the current user. Companion bridge providers call this method directly
     * in the main user.
     */
    override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? =
        routing.resolve(protocol, source, target)

    /**
     * Resolves by inbound: [COMPANION_TUN_INBOUND] goes to the App-installed [CompanionOwnerBridge],
     * every other inbound resolves in the current user.
     */
    override fun resolve(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
        inboundName: String?,
    ): String? = routing.resolve(protocol, source, target, inboundName)

    private fun resolveInUser(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? {
        val uid = ownerUid(protocol, source, target) ?: return null
        return nameOf(uid)
    }

    fun close() {
        if (!registered) return
        registered = false
        context.unregisterReceiver(packageChanges)
    }

    private fun ownerUid(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return ProcNetSockets.ownerUid(protocol, source)
        }
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.getConnectionOwnerUid(protocol, source, target)
            .takeIf { it != Process.INVALID_UID }
    }

    private fun nameOf(uid: Int): String? {
        val table = synchronized(lock) { names ?: loadNames().also { names = it } }
        return table[uid % PER_USER_RANGE]
    }

    /** Keyed by app id, so a package resolves the same way in every user. */
    private fun loadNames(): Map<Int, String> {
        val started = System.nanoTime()
        val table = context.packageManager.getInstalledPackages(0)
            .filter { it.applicationInfo != null }
            .groupBy { it.uidOwner() }
            .map { (owner, packages) ->
                val info = packages.first()
                val name = if (packages.size == 1) info.packageName else owner
                info.applicationInfo!!.uid % PER_USER_RANGE to name
            }
            .toMap()
        Log.i(TAG, "Mapped ${table.size} uids in ${(System.nanoTime() - started) / 1_000_000} ms")
        return table
    }

    private fun PackageInfo.uidOwner(): String =
        sharedUserId?.takeIf { it.isNotBlank() } ?: packageName

    private companion object {
        const val TAG = "tekit-vpn"
        const val PER_USER_RANGE = 100_000
    }
}

/**
 * Routes owner lookups by mihomo inbound. `companion-tun` is answered by the Companion App's
 * installed [CompanionOwnerBridge]; every other inbound resolves the owner in the current user. An
 * absent bridge or a null answer stays unknown.
 */
internal class ConnectionOwnerRouting(
    private val local: (Int, InetSocketAddress, InetSocketAddress) -> String?,
    private val companionBridge: () -> CompanionOwnerBridge? = { CompanionOwnerBridgeRegistry.bridge },
) : ConnectionOwnerResolver {
    override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? =
        local(protocol, source, target)

    override fun resolve(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
        inboundName: String?,
    ): String? = when (inboundName) {
        COMPANION_TUN_INBOUND -> companionBridge()?.resolve(protocol, source, target)
        else -> resolve(protocol, source, target)
    }
}
