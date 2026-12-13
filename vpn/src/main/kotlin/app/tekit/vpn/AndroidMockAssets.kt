package app.tekit.vpn

import android.content.Context
import app.tekit.rewriter.rules.MapMockAssets
import app.tekit.rewriter.rules.MockAssets
import app.tekit.rewriter.rules.Rules
import java.io.IOException

/**
 * The five local-policy bodies packaged from the repository's `mock/` directory. A missing body is a
 * packaging error, not a route that silently reaches the origin.
 */
class AndroidMockAssets(context: Context) : MockAssets {
    private val assets = MapMockAssets(
        Rules.assetNames.associateWith { name ->
            try {
                context.assets.open(name).use { it.readBytes() }
            } catch (error: IOException) {
                throw IOException("Missing packaged mock asset $name", error)
            }
        },
    )

    override fun asset(path: String): ByteArray? = assets.asset(path)
}
