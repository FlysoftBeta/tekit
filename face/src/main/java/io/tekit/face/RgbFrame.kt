package io.tekit.face

import android.graphics.Bitmap
import kotlin.math.floor

internal class RgbFrame(val width: Int, val height: Int, private val pixels: IntArray) {
    constructor(bitmap: Bitmap) : this(bitmap.width, bitmap.height, IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    })

    fun tensor(
        size: Int,
        bgr: Boolean = false,
        inputScale: Float = 1f / 255f,
        position: (Int, Int) -> Point,
    ): FloatArray {
        val plane = size * size
        val output = FloatArray(3 * plane)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val source = position(x, y)
                val i = y * size + x
                for (channel in 0..2) {
                    val shift = if (bgr) channel * 8 else (2 - channel) * 8
                    output[channel * plane + i] = sample(source, shift) * inputScale
                }
            }
        }
        return output
    }

    private fun sample(point: Point, shift: Int): Float {
        if (point.x <= -1 || point.x >= width || point.y <= -1 || point.y >= height) return 0f
        val x = floor(point.x).toInt()
        val y = floor(point.y).toInt()
        val dx = point.x - x
        val dy = point.y - y
        fun channel(px: Int, py: Int): Int =
            if (px in 0 until width && py in 0 until height) {
                pixels[py * width + px] shr shift and 255
            } else {
                0
            }
        val top = channel(x, y) * (1 - dx) + channel(x + 1, y) * dx
        val bottom = channel(x, y + 1) * (1 - dx) + channel(x + 1, y + 1) * dx
        return top * (1 - dy) + bottom * dy
    }
}
