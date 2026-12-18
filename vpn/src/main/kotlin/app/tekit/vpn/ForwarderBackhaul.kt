package app.tekit.vpn

/**
 * The daemon connection that carries the main-user forwarder's TUN to the managed core.
 *
 * The forwarder creates and keeps its full-route TUN only while [isAvailable] is true. Without the
 * daemon the TUN has no handler, so the App reports its attached daemon here before the VPN
 * service can run.
 */
fun interface ForwarderBackhaul {
    fun isAvailable(): Boolean
}

/** The backhaul installed for the App process; the default refuses a forwarder TUN. */
object ForwarderBackhaulRegistry {
    @Volatile
    var backhaul: ForwarderBackhaul = ForwarderBackhaul { false }
}
