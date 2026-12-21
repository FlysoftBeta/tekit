package app.tekit.vpn

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.Flow

/** A duplicated companion TUN descriptor together with the token of the offer that produced it. */
data class CompanionTunLease(
    val fd: ParcelFileDescriptor,
    val token: String,
)

/** The App's backhaul for the Core VPN service in the Managed Profile. */
interface CoreBackhaul : CompanionOwnerBridge {
    /** The current Companion session ID, or null when the peer is disconnected. */
    val companionSessionIds: Flow<Long?>

    /** Returns a reader-owned TUN lease only for the specified live Companion session. */
    fun take(sessionId: Long): CompanionTunLease?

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
