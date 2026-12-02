package app.tekit

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score

/** A tile's background and the color of everything drawn on it. */
@Immutable
internal data class TileColors(val container: Color, val content: Color)

/** Material 3 color extraction for task tiles: one seed per tile. */
internal object TileColor {
    /** The seed of an app's icon. */
    fun seed(icon: ImageBitmap): Int = seed(pixels(icon))

    /** An image without a usable color gives [NEUTRAL]. */
    fun seed(pixels: IntArray): Int {
        val opaque = pixels.filter { it ushr 24 == 0xFF }.toIntArray()
        if (opaque.isEmpty()) return NEUTRAL
        return Score.score(QuantizerCelebi.quantize(opaque, MAX_COLORS), 1, NEUTRAL).first()
    }

    /** Both colors come from one palette, far enough apart in tone for any text size. */
    fun colors(seed: Int, dark: Boolean): TileColors {
        val hct = Hct.fromInt(seed)
        val palette = TonalPalette.fromHueAndChroma(hct.hue, minOf(hct.chroma, MAX_CHROMA))
        return if (dark) {
            TileColors(container = Color(palette.tone(17)), content = Color(palette.tone(95)))
        } else {
            TileColors(container = Color(palette.tone(88)), content = Color(palette.tone(10)))
        }
    }

    private fun pixels(image: ImageBitmap): IntArray {
        val source = image.asAndroidBitmap()
        // Hardware bitmaps cannot be read back.
        val readable = if (source.config == Bitmap.Config.HARDWARE) {
            source.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            source
        }
        val scaled = Bitmap.createScaledBitmap(readable, SIDE, SIDE, true)
        return IntArray(SIDE * SIDE).also { scaled.getPixels(it, 0, SIDE, 0, 0, SIDE, SIDE) }
    }

    const val NEUTRAL = 0xFF808080.toInt()
    private const val SIDE = 64
    private const val MAX_COLORS = 64
    private const val MAX_CHROMA = 40.0
}
