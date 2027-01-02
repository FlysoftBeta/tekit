package app.tekit.dock

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntRect

private const val SAMPLE_SIDE = 96
private const val BLACK_MASK = 0x00F8F8F8
private const val CONTRAST_MASK = 0x00E0E0E0

/** Normalizes a screen before it supplies the card's pixels and palette. */
internal fun dockThumbnail(bitmap: Bitmap, cachedTint: TileTint? = null): DockThumbnail? {
    val width = minOf(bitmap.width, SAMPLE_SIDE)
    val height = minOf(bitmap.height, SAMPLE_SIDE)
    val sample = Bitmap.createScaledBitmap(bitmap, width, height, false)
    val pixels = IntArray(width * height)
    try {
        sample.getPixels(pixels, 0, width, 0, 0, width, height)
    } finally {
        if (sample !== bitmap) sample.recycle()
    }
    if (pixels.all { it and BLACK_MASK == 0 }) return null
    val bounds = dockSnapshotContent(pixels, width, height)
    val content = if (bounds == null) bitmap else {
        val left = bounds.left * bitmap.width / width
        val top = bounds.top * bitmap.height / height
        val right = (bounds.right * bitmap.width + width - 1) / width
        val bottom = (bounds.bottom * bitmap.height + height - 1) / height
        Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
    }
    val image = content.asImageBitmap()
    return DockThumbnail(image, cachedTint?.takeIf { content === bitmap } ?: TileColor.thumbnailTint(image))
}

/**
 * Recognizes the large, one-sided black bands that can surround the task layer in a snapshot.
 * A visible boundary is required so a dark screen or a sparse UI on black keeps its framing.
 */
internal fun dockSnapshotContent(pixels: IntArray, width: Int, height: Int): IntRect? {
    if (width < 16 || height < 16) return null
    fun padding(cross: Int, pixel: (Int) -> Int): Boolean {
        var visible = 0
        for (i in 0 until cross) {
            if (pixel(i) and BLACK_MASK != 0 && ++visible > cross / 32) return false
        }
        return true
    }
    val firstColumn = (0 until width).firstOrNull { x -> !padding(height) { y -> pixels[y * width + x] } }
        ?: return null
    val lastColumn = (width - 1 downTo firstColumn).first { x -> !padding(height) { y -> pixels[y * width + x] } }
    val firstRow = (0 until height).firstOrNull { y -> !padding(width) { x -> pixels[y * width + x] } }
        ?: return null
    val lastRow = (height - 1 downTo firstRow).first { y -> !padding(width) { x -> pixels[y * width + x] } }

    fun hasBand(size: Int, start: Int, opposite: Int): Boolean =
        start >= (size + 7) / 8 && opposite <= size / 16 && size - start >= size / 4

    val leftGap = firstColumn
    val rightGap = width - lastColumn - 1
    val topGap = firstRow
    val bottomGap = height - lastRow - 1
    val left = if (hasBand(width, leftGap, rightGap)) firstColumn else 0
    val right = if (hasBand(width, rightGap, leftGap)) lastColumn + 1 else width
    val top = if (hasBand(height, topGap, bottomGap)) firstRow else 0
    val bottom = if (hasBand(height, bottomGap, topGap)) lastRow + 1 else height
    if (left == 0 && top == 0 && right == width && bottom == height) return null

    fun columnHasContent(x: Int) =
        (top until bottom).count { y -> pixels[y * width + x] and CONTRAST_MASK != 0 } * 2 >= bottom - top
    fun rowHasContent(y: Int) =
        (left until right).count { x -> pixels[y * width + x] and CONTRAST_MASK != 0 } * 2 >= right - left

    val crop = IntRect(
        if (left > 0 && (left until minOf(left + 3, right)).any(::columnHasContent)) left else 0,
        if (top > 0 && (top until minOf(top + 3, bottom)).any(::rowHasContent)) top else 0,
        if (right < width && (maxOf(left, right - 3) until right).any(::columnHasContent)) right else width,
        if (bottom < height && (maxOf(top, bottom - 3) until bottom).any(::rowHasContent)) bottom else height,
    )
    return crop.takeUnless { it.width == width && it.height == height }
}
