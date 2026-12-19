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
 * [offer] leaves [tun] with the caller and publishes a separately owned duplicate tagged with
 * [token]. [take] returns a reader-owned duplicate and the publication's token when a TUN is
 * available. [withdraw] releases the publication.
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
