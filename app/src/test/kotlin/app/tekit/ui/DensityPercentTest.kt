package app.tekit.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DensityPercentTest {
    @Test
    fun oneHundredPercentIsTheIdentity() {
        assertEquals(320, DensityPercent.targetDensity(320, 100))
        assertEquals(480, DensityPercent.targetDensity(480, 100))
        assertEquals(560, DensityPercent.targetDensity(560, 100))
    }

    @Test
    fun targetDensityRoundsToTheNearestDpi() {
        // 480 * 71% = 340.8 -> 341, 480 * 73% = 350.4 -> 350.
        assertEquals(341, DensityPercent.targetDensity(480, 71))
        assertEquals(350, DensityPercent.targetDensity(480, 73))
    }

    @Test
    fun targetDensityClampsThePercentageRange() {
        assertEquals(336, DensityPercent.targetDensity(480, 10))
        assertEquals(720, DensityPercent.targetDensity(480, 200))
    }

    @Test
    fun percentOfRoundsTheCurrentDensity() {
        assertEquals(100, DensityPercent.percentOf(480, 480))
        assertEquals(110, DensityPercent.percentOf(480, 528))
        assertEquals(88, DensityPercent.percentOf(480, 420))
    }
}
