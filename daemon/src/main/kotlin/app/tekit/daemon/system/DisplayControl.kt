package app.tekit.daemon.system

/**
 * The density operations a display density owner exposes to the display RPC surface.
 */
internal interface DisplayControl {
    fun baseline(): Int

    fun tryDensity(density: Int): Int

    fun confirm()

    fun cancel()
}
