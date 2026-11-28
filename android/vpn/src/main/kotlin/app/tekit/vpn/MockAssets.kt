package app.tekit.vpn

import android.content.Context
import java.io.FileNotFoundException

/**
 * Reads the network mock bodies bundled as App assets. The repository's `mock/` directory is an
 * assets root of the App, so each body is available by its file name.
 */
internal object MockAssets {
    fun reader(context: Context): (String) -> String? {
        val assets = context.assets
        return { name ->
            try {
                assets.open(name).bufferedReader().use { it.readText() }
            } catch (_: FileNotFoundException) {
                null
            }
        }
    }
}
