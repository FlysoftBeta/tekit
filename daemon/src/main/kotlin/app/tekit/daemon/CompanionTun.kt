package app.tekit.daemon

import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.protocol.describe
import java.io.IOException

/** A taken duplicate of the held TUN together with the token that identifies its source TUN. */
internal data class TakenCompanionTun<T>(val tun: T, val token: String)

private data class HeldCompanionTun<T>(val tun: T, val token: String)

/**
 * Holds at most one descriptor offered by the companion role for the primary user's TUN and hands
 * out duplicates to the primary role, each take paired with the held token.
 *
 * An offer with the held token keeps the held descriptor and closes the offered one; an offer with
 * another token replaces the held descriptor and closes the replaced one. [take] returns a new
 * duplicate while the held descriptor and token stay for later takes; [withdraw] and [close]
 * release the held descriptor and token. The store does not read or parse VPN configuration.
 *
 * [T] binds the descriptor type: the daemon uses [ParcelFileDescriptor] through
 * [androidCompanionTun], while the hold, replace, duplicate and release rules stay independent of
 * Android.
 */
internal class CompanionTun<T>(
    private val duplicate: (T) -> T,
    private val closeDescriptor: (T) -> Unit,
) {
    private val lock = Any()
    private var held: HeldCompanionTun<T>? = null

    /**
     * Offers [tun] under [token]. With the held token, the store closes [tun] and keeps the held
     * descriptor; with another token it closes the held descriptor and stores [tun]. The store owns
     * [tun] after this call.
     */
    fun offer(tun: T, token: String) {
        val release = synchronized(lock) {
            val current = held
            when {
                current == null -> {
                    held = HeldCompanionTun(tun, token)
                    null
                }
                current.token == token -> {
                    if (current.tun === tun) null else tun
                }
                else -> {
                    held = HeldCompanionTun(tun, token)
                    current.tun
                }
            }
        }
        release?.let(closeDescriptor)
    }

    /** Returns a new duplicate of the held descriptor with its token, or null when none is held. */
    fun take(): TakenCompanionTun<T>? = synchronized(lock) {
        held?.let { current ->
            TakenCompanionTun(duplicate(current.tun), current.token)
        }
    }

    /** Closes and clears the held descriptor and token when present. */
    fun withdraw() {
        val previous = synchronized(lock) {
            val old = held
            held = null
            old
        }
        previous?.let { closeDescriptor(it.tun) }
    }

    /** Releases the held descriptor and token; safe to call more than once. */
    fun close() = withdraw()
}

/**
 * The daemon's store over Android descriptors. [ParcelFileDescriptor.dup] gives each take its own
 * descriptor on Android 9 and later, so closing the returned descriptor leaves the held one open.
 */
internal fun androidCompanionTun(): CompanionTun<ParcelFileDescriptor> = CompanionTun(
    duplicate = { tun -> tun.dup() },
    closeDescriptor = ::closeCompanionTun,
)

private fun closeCompanionTun(tun: ParcelFileDescriptor) {
    try {
        tun.close()
    } catch (failure: IOException) {
        Log.w(TAG, "could not close the companion TUN: ${failure.describe()}", failure)
    }
}

private const val TAG = "tekit-daemon-tun"
