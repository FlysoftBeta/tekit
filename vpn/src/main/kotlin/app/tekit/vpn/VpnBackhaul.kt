package app.tekit.vpn

import android.os.ParcelFileDescriptor

/** A duplicated companion TUN descriptor together with the token of the offer that produced it. */
data class CompanionTunLease(
    val fd: ParcelFileDescriptor,
    val token: String,
)

/** The App's backhaul for the Core VPN service in the Managed Profile. */
interface CoreBackhaul : CompanionOwnerBridge {
    /** Returns a reader-owned duplicate and the publication's token when a TUN is available. */
    fun take(): CompanionTunLease?

    /** Reports core readiness and the token of the mounted Companion TUN, when present. */
    fun reportCoreTun(ready: Boolean, token: String?)
}

/** The App's backhaul for the forwarder VPN service in Main User. */
interface ForwarderBackhaul {
    /**
     * Publishes a separately owned duplicate tagged with [token] or checks the existing publication.
     * The caller retains [tun]. Returns false when the publication times out waiting for Primary
     * to mount it. Backhaul unavailability and publication failures throw.
     */
    suspend fun offer(tun: ParcelFileDescriptor, token: String): Boolean

    /** Releases a publication with the matching service token. */
    suspend fun withdraw(token: String)

    /** Whether the forwarder has a backhaul ready to take its TUN. */
    fun isReady(): Boolean

    /** Whether the core mounted the forwarder's current TUN. */
    fun forwarderAttached(): Boolean
}
