package io.tekit.face

import org.junit.Assert.assertEquals
import org.junit.Test

class PoseCropTest {
    private val reference = listOf(Point(0f, 0f), Point(40f, 0f), Point(20f, 20f), Point(5f, 40f), Point(35f, 40f))

    @Test
    fun fitsIndependentVerticalScaleInRotatedImageCoordinates() {
        val image = reference.map { Point(100f - it.y * 0.8f, 50f + it.x) }
        val warp = EyeAxisWarp.fit(reference, image, allowShear = false)
        assertEquals(1f, warp.horizontalScale, 0.0001f)
        assertEquals(0.8f, warp.verticalScale, 0.0001f)
        assertEquals(image[2], warp.project(reference[2].x, reference[2].y))
    }

    @Test
    fun capsAnisotropyAndShearForCollapsedLandmarks() {
        val image = reference.map { Point(it.x + it.y, it.y * 0.1f) }
        val warp = EyeAxisWarp.fit(reference, image, allowShear = true)
        assertEquals(0.72f, warp.verticalScale, 0.0001f)
        assertEquals(0.22f, warp.shear, 0.0001f)
    }
}
