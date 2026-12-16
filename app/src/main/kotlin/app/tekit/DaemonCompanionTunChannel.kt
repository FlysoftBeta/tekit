package app.tekit

import android.os.ParcelFileDescriptor
import app.tekit.vpn.CompanionTunChannel
import app.tekit.vpn.CompanionTunLease

/**
 * The App's [CompanionTunChannel] over the live daemon session.
 *
 * [offer] hands the caller's descriptor to the daemon under its token without closing it.
 * [withdraw] clears the descriptor and token the daemon holds. [take] returns a new duplicate and
 * its token, both owned by the caller, or null when the daemon holds none.
 */
internal class DaemonCompanionTunChannel(
    private val client: DaemonClient,
) : CompanionTunChannel {
    override suspend fun offer(tun: ParcelFileDescriptor, token: String) {
        client.offerCompanionTun(tun, token)
    }

    override suspend fun withdraw() {
        client.withdrawCompanionTun()
    }

    override fun take(): CompanionTunLease? = client.takeCompanionTun()
}
