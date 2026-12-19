package app.tekit

/** One startup track armed after the first unlock. */
internal enum class StartupTrack {
    /** The Companion's daemon activation listener and automatic activation. */
    ACTIVATION,

    /** The Primary's watch over its own core VPN service. */
    CORE_VPN,

    /** The Companion's watch over its Android VPN policy and cross-profile session. */
    FORWARDER_VPN,
}

/** The startup tracks each runtime role arms. */
internal object StartupTracks {
    fun of(role: RuntimeRole): Set<StartupTrack> =
        when (role) {
            RuntimeRole.PRIMARY -> setOf(StartupTrack.CORE_VPN)
            RuntimeRole.COMPANION -> setOf(StartupTrack.ACTIVATION, StartupTrack.FORWARDER_VPN)
            RuntimeRole.UNSUPPORTED -> emptySet()
        }
}
