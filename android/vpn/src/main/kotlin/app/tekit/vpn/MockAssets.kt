package app.tekit.vpn

import android.content.Context
import java.io.IOException

/**
 * Reads the network mock bodies bundled as App assets. The repository's `mock/` directory is added
 * as an assets root, so the files are available by name; the `mock/` prefix is kept as a fallback
 * for packaging that nests them.
 */
internal object MockAssets {
    fun reader(context: Context): (String) -> String? {
        val assets = context.assets
        return { name ->
            listOf("mock/$name", name).firstNotNullOfOrNull { path ->
                try {
                    assets.open(path).bufferedReader().use { it.readText() }
                } catch (_: IOException) {
                    null
                }
            }
        }
    }
}
