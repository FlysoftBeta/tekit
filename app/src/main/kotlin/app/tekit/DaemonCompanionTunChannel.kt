package app.tekit

import android.os.ParcelFileDescriptor
import app.tekit.vpn.CompanionTunChannel

/**
 * The App's [CompanionTunChannel] over the live daemon session.
 *
 * [offer] hands the caller's descriptor to the daemon without closing it. [withdraw] clears the
 * descriptor the daemon holds. [take] returns a new duplicate owned by the caller, or null when the
 * daemon holds none.
 */
internal class DaemonCompanionTunChannel(
    private val client: DaemonClient,
) : CompanionTunChannel {
    override suspend fun offer(tun: ParcelFileDescriptor) {
        client.offerCompanionTun(tun)
    }

    override suspend fun withdraw() {
        client.withdrawCompanionTun()
    }

    override fun take(): ParcelFileDescriptor? = client.takeCompanionTun()
}
