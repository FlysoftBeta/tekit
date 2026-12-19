package app.tekit.vpn

/**
 * The connection that carries the Main User forwarder's TUN to the Managed core.
 *
 * The forwarder creates and keeps its full-route TUN only while [isAvailable] is true.
 */
fun interface ForwarderBackhaul {
    fun isAvailable(): Boolean
}

/** The backhaul installed for the App process; the default refuses a forwarder TUN. */
object ForwarderBackhaulRegistry {
    @Volatile
    var backhaul: ForwarderBackhaul = ForwarderBackhaul { false }
}
