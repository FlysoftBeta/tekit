package app.tekit.daemon.daemon

import app.tekit.daemon.core.SystemdProcess

/**
 * Teksystemd's ordinary runtime entrypoint, started by `current/teksystemd daemon`. It owns the
 * App-facing RPC surface and the system-wide maintenance tasks; it keeps no state of its own.
 */
object TekdaemonMain {
    @JvmStatic
    fun main(args: Array<String>) {
        SystemdProcess.start("daemon")
    }
}
