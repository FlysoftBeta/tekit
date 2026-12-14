package app.tekit.dock

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score
import java.util.concurrent.ConcurrentHashMap

/** A tile's background and the color of everything drawn on it. */
@Immutable
internal data class TileColors(val container: Color, val content: Color)

/** What a tile's colors derive from; [dark] is null when the theme decides. */
@Immutable
internal data class TileTint(val seed: Int, val dark: Boolean?) {
    companion object {
        val Neutral = TileTint(TileColor.NEUTRAL, dark = null)
    }
}

/** Material 3 color extraction for task tiles: one seed per tile. */
internal object TileColor {
    /**
     * A tile showing a screen takes that screen's tint; an icon-only tile takes the icon's color
     * and follows the theme.
     */
    fun tileTint(thumbnail: TileTint?, icon: Int?): TileTint =
        thumbnail ?: icon?.let { TileTint(it, dark = null) } ?: TileTint.Neutral

    /** The tint of a thumbnail: its dominant color, light or dark like the screen. */
    fun thumbnailTint(thumbnail: ImageBitmap): TileTint =
        pixels(thumbnail).let { TileTint(seed(it), isDark(it)) }

    fun isDark(pixels: IntArray): Boolean = pixels
        .map { 0.299 * (it shr 16 and 0xFF) + 0.587 * (it shr 8 and 0xFF) + 0.114 * (it and 0xFF) }
        .average() < 128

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
        val key = (seed.toLong() shl 1) or (if (dark) 1L else 0L)
        val colors = palettes.getOrPut(key) { palette(seed, dark) }
        if (palettes.size > MAX_PALETTES) palettes.clear()
        return colors
    }

    private fun palette(seed: Int, dark: Boolean): TileColors {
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
    private val palettes = ConcurrentHashMap<Long, TileColors>()
    private const val SIDE = 64
    private const val MAX_COLORS = 64
    private const val MAX_CHROMA = 40.0
    private const val MAX_PALETTES = 512
}
