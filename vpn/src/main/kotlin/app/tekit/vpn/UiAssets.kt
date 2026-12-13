package app.tekit.vpn

import android.content.Context
import android.content.res.AssetManager
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Installs the packaged metacubexd build into the mihomo UI directory. The marker file lets a new
 * build replace the previous one without trusting whatever the kernel wrote next to it.
 */
object UiAssets {
    private const val ASSET_DIR = "metacubexd"
    private const val VERSION = "metacubexd-1.278.1"

    fun install(context: Context): File {
        val directory = ProfileStore(context).uiDir
        val marker = directory.resolve(".version")
        if (marker.readTextIfPresent() == VERSION) return directory

        if (!directory.deleteRecursively()) throw IOException("Cannot replace metacubexd assets")
        copyAssets(context.assets, ASSET_DIR, directory)
        marker.writeAtomically(VERSION)
        return directory
    }

    private fun copyAssets(assets: AssetManager, path: String, destination: File) {
        val children = assets.list(path).orEmpty()
        if (children.isEmpty()) {
            assets.open(path).use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            Files.createDirectories(destination.toPath())
            for (child in children) {
                copyAssets(assets, "$path/$child", destination.resolve(child))
            }
        }
    }
}
