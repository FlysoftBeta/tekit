package app.tekit.state

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayScaleTest {
    @Test
    fun `every step survives the density round trip`() {
        for (baseline in listOf(160, 213, 240, 320, 420)) {
            for (percent in DisplayScale.MIN_PERCENT..DisplayScale.MAX_PERCENT step DisplayScale.STEP_PERCENT) {
                val density = DisplayScale.density(baseline, percent)
                assertEquals(percent, DisplayScale.snap(DisplayScale.percent(baseline, density).toFloat()))
            }
            assertEquals(baseline, DisplayScale.density(baseline, 100))
        }
    }

    @Test
    fun `a larger scale is a higher density, like Windows scaling`() {
        assertEquals(480, DisplayScale.density(320, 150))
        assertEquals(125, DisplayScale.percent(320, 400))
    }

    @Test
    fun `positions snap inside the range`() {
        assertEquals(105, DisplayScale.snap(104.2f))
        assertEquals(DisplayScale.MIN_PERCENT, DisplayScale.snap(12f))
        assertEquals(DisplayScale.MAX_PERCENT, DisplayScale.snap(400f))
    }
}
