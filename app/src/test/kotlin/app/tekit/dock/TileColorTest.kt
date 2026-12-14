package app.tekit.dock

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.materialkolor.hct.Hct
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TileColorTest {
    private val red = 0xFFD32F2F.toInt()
    private val blue = 0xFF1976D2.toInt()
    private val white = 0xFFFFFFFF.toInt()

    private fun hue(seed: Int) = Hct.fromInt(seed).hue

    @Test
    fun `a colored area decides over a larger plain one`() {
        val seed = TileColor.seed(IntArray(800) { if (it < 200) blue else white })
        assertEquals(hue(blue), hue(seed), 10.0)
    }

    @Test
    fun `images without color or opaque pixels are neutral`() {
        assertEquals(TileColor.NEUTRAL, TileColor.seed(IntArray(400) { white }))
        assertEquals(TileColor.NEUTRAL, TileColor.seed(IntArray(400)))
        assertEquals(TileColor.NEUTRAL, TileColor.seed(IntArray(0)))
    }

    @Test
    fun `a thumbnail's brightness picks the tone`() {
        assertEquals(false, TileColor.isDark(IntArray(10) { white }))
        assertEquals(true, TileColor.isDark(IntArray(10) { 0xFF101010.toInt() }))
    }

    @Test
    fun `a shown screen decides over the icon, an icon-only tile follows the theme`() {
        val screen = TileTint(blue, dark = true)
        assertEquals(screen, TileColor.tileTint(screen, red))
        assertEquals(TileTint(red, dark = null), TileColor.tileTint(null, red))
        assertEquals(TileTint.Neutral, TileColor.tileTint(null, null))
    }

    @Test
    fun `text on a tile keeps a 7 to 1 contrast`() {
        for (seed in listOf(red, blue, 0xFFFFEB3B.toInt(), TileColor.NEUTRAL)) {
            for (dark in listOf(true, false)) {
                val colors = TileColor.colors(seed, dark)
                assertTrue("$seed dark=$dark", contrast(colors.container, colors.content) >= 7f)
            }
        }
    }

    @Test
    fun `a seed and theme reuse one palette`() {
        assertSame(TileColor.colors(red, dark = true), TileColor.colors(red, dark = true))
        assertSame(TileColor.colors(blue, dark = false), TileColor.colors(blue, dark = false))
    }

    private fun contrast(a: Color, b: Color): Float {
        val (low, high) = listOf(a.luminance(), b.luminance()).sorted()
        return (high + 0.05f) / (low + 0.05f)
    }
}
