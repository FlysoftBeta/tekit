package app.tekit.vpn

import android.os.ParcelFileDescriptor

/** A duplicated companion TUN descriptor together with the token of the offer that produced it. */
data class CompanionTunLease(
    val fd: ParcelFileDescriptor,
    val token: String,
)

/**
 * The App-side channel that carries the main user TUN between the companion and core VPN roles.
 *
 * [offer] leaves [tun] with the caller and hands the daemon its own duplicate tagged with [token].
 * [take] returns a new duplicate owned by the caller together with the token of the offer it came
 * from, or null when the daemon holds no descriptor; a daemon that cannot be reached throws.
 * [withdraw] clears the descriptor the daemon holds.
 */
interface CompanionTunChannel {
    suspend fun offer(tun: ParcelFileDescriptor, token: String)

    fun take(): CompanionTunLease?

    suspend fun withdraw()
}

/** The channel the App installs for the current process; null until the App has installed it. */
object CompanionTunChannelRegistry {
    @Volatile
    var channel: CompanionTunChannel? = null
}
