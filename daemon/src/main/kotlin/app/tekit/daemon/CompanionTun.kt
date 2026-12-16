package app.tekit.daemon

import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.protocol.describe
import java.io.IOException

/**
 * Holds at most one descriptor offered by the companion role for the primary user's TUN and hands
 * out duplicates to the primary role.
 *
 * [offer] replaces the held descriptor and closes the one it replaces; [take] returns a new
 * duplicate while the held descriptor stays open for later takes; [withdraw] and [close] release
 * the held descriptor. The store does not read or parse VPN configuration.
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
    private var held: T? = null

    /** Holds [tun], closing the descriptor it replaces. The store owns [tun] after this call. */
    fun offer(tun: T) {
        val previous = synchronized(lock) {
            val old = held
            held = tun
            old
        }
        if (previous != null && previous !== tun) {
            closeDescriptor(previous)
        }
    }

    /** Returns a new duplicate of the held descriptor, or null when none is held. */
    fun take(): T? = synchronized(lock) {
        held?.let(duplicate)
    }

    /** Closes and clears the held descriptor when present. */
    fun withdraw() {
        val previous = synchronized(lock) {
            val old = held
            held = null
            old
        }
        previous?.let(closeDescriptor)
    }

    /** Releases the held descriptor; safe to call more than once. */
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
