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

/** Confirms absence across observations so a gap during handoff does not trigger activation. */
internal class DaemonAbsenceConfirmation {
    private var absentSinceMs: Long? = null

    fun isConfirmed(presence: DaemonPresence, nowMs: Long): Boolean {
        if (presence != DaemonPresence.ABSENT) {
            absentSinceMs = null
            return false
        }
        val since = absentSinceMs ?: nowMs.also { absentSinceMs = it }
        return nowMs - since >= ABSENCE_CONFIRM_MS
    }

    private companion object {
        const val ABSENCE_CONFIRM_MS = 3_000L
    }
}
