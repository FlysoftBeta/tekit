package io.tekit.face

import kotlin.math.hypot

/** Experimental crop variants for cross-pose comparison. */
internal enum class CropAlignment { SIMILARITY, EYE_AXIS, EYE_AXIS_SHEAR }

internal data class EyeAxisWarp(
    val referenceOrigin: Point,
    val imageOrigin: Point,
    val eyeAxis: Point,
    val horizontalScale: Float,
    val verticalScale: Float,
    val shear: Float,
) {
    fun project(x: Float, y: Float): Point {
        val dy = y - referenceOrigin.y
        val along = (x - referenceOrigin.x) * horizontalScale + dy * shear
        val across = dy * verticalScale
        return Point(imageOrigin.x + eyeAxis.x * along - eyeAxis.y * across,
            imageOrigin.y + eyeAxis.y * along + eyeAxis.x * across)
    }

    companion object {
        fun fit(reference: List<Point>, image: List<Point>, allowShear: Boolean): EyeAxisWarp {
            val referenceEye = midpoint(reference[0], reference[1])
            val imageEye = midpoint(image[0], image[1])
            val referenceMouth = midpoint(reference[3], reference[4])
            val imageMouth = midpoint(image[3], image[4])
            val dx = image[1].x - image[0].x
            val dy = image[1].y - image[0].y
            val eyeSpan = hypot(dx, dy)
            val axis = Point(dx / eyeSpan, dy / eyeSpan)
            val scale = eyeSpan / hypot(reference[1].x - reference[0].x, reference[1].y - reference[0].y)
            val mouthX = imageMouth.x - imageEye.x
            val mouthY = imageMouth.y - imageEye.y
            val referenceHeight = referenceMouth.y - referenceEye.y
            val projectedHeight = mouthY * axis.x - mouthX * axis.y
            val vertical = (projectedHeight / referenceHeight).coerceIn(scale * 0.72f, scale * 1.28f)
            val projectedShift = mouthX * axis.x + mouthY * axis.y
            val expectedShift = (referenceMouth.x - referenceEye.x) * scale
            val shear = if (allowShear) {
                ((projectedShift - expectedShift) / referenceHeight).coerceIn(-scale * 0.22f, scale * 0.22f)
            } else {
                0f
            }
            return EyeAxisWarp(referenceEye, imageEye, axis, scale, vertical, shear)
        }

        private fun midpoint(first: Point, second: Point) =
            Point((first.x + second.x) / 2, (first.y + second.y) / 2)
    }
}
