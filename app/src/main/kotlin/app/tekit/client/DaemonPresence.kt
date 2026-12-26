package app.tekit.client

import android.net.LocalSocket
import android.net.LocalSocketAddress
import app.tekit.protocol.Endpoints
import java.io.IOException

/** What the daemon's instance lock tells about the daemon process. */
internal enum class DaemonPresence {
    /** A daemon holds the lock, attached or not. */
    PRESENT,

    /** Nothing holds the lock. */
    ABSENT,

    /** The probe failed in a way that says neither. */
    UNKNOWN,
    ;

    companion object {
        /**
         * Connects to the instance lock and sends nothing. SELinux may keep the App from reaching
         * the daemon's socket, but the kernel looks the name up first: without a holder the connect
         * is refused, with one it succeeds or is denied.
         */
        fun probe(): DaemonPresence = try {
            LocalSocket().use { socket ->
                socket.connect(
                    LocalSocketAddress(
                        Endpoints.INSTANCE_LOCK_NAME,
                        LocalSocketAddress.Namespace.ABSTRACT,
                    ),
                )
            }
            PRESENT
        } catch (failure: IOException) {
            of(failure.message)
        }

        /** Classifies the `strerror` text, the only detail a failed [LocalSocket] connect gives. */
        fun of(connectFailure: String?): DaemonPresence = when {
            connectFailure == null -> UNKNOWN
            connectFailure.contains("Connection refused") -> ABSENT
            connectFailure.contains("Permission denied") -> PRESENT
            else -> UNKNOWN
        }
    }
}
