package app.tekit.rewriter.rules

/**
 * The fixed OEM assets the local-policy routes answer with. The VPN/App reads them from its
 * packaged `mock/` files; tests use the investigation `rules/` files. A null asset disables that
 * route for the request, which then reaches the origin.
 */
fun interface MockAssets {
    fun asset(path: String): ByteArray?
}

/** An in-memory asset table keyed by the file name, e.g. `teamanage.json`. */
class MapMockAssets(assets: Map<String, ByteArray>) : MockAssets {
    private val assets = assets.toMap()

    override fun asset(path: String): ByteArray? = this.assets[path]
}
