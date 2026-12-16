package app.tekit.vpn

import android.os.ParcelFileDescriptor

/**
 * The App-side channel that carries the main user TUN between the companion and core VPN roles.
 *
 * [offer] leaves [tun] with the caller and hands the daemon its own duplicate. [take] returns a new
 * duplicate owned by the caller, or null when the daemon holds no descriptor; a daemon that cannot
 * be reached throws. [withdraw] clears the descriptor the daemon holds.
 */
interface CompanionTunChannel {
    suspend fun offer(tun: ParcelFileDescriptor)

    suspend fun withdraw()

    fun take(): ParcelFileDescriptor?
}

/** The channel the App installs for the current process; null until the App has installed it. */
object CompanionTunChannelRegistry {
    @Volatile
    var channel: CompanionTunChannel? = null
}
