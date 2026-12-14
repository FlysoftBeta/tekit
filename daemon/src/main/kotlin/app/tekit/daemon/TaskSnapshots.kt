package app.tekit.daemon

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Build

/**
 * Converts a `TaskSnapshot`'s `GraphicBuffer` into a software bitmap.
 *
 * `GraphicBuffer` and the `Bitmap` factories that accept it are hidden, so both are reached by
 * reflection. The framework wraps the buffer without copying it; the pixels are then read back
 * through the GPU into memory.
 */
internal object TaskSnapshots {
    /**
     * Null when the framework cannot wrap the buffer's pixel format or read it back. The caller
     * owns the result and recycles it.
     */
    @Throws(ReflectiveOperationException::class)
    fun toBitmap(graphicBuffer: Any): Bitmap? {
        val hardware = wrap(graphicBuffer) ?: return null
        return try {
            hardware.copy(Bitmap.Config.ARGB_8888, false)
        } finally {
            hardware.recycle()
        }
    }

    /** Android 9 has `createHardwareBitmap(GraphicBuffer)`; Android 10 names it `wrapHardwareBuffer`. */
    private fun wrap(graphicBuffer: Any): Bitmap? {
        val bufferClass = graphicBuffer.javaClass
        val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Bitmap::class.java
                .getMethod("wrapHardwareBuffer", bufferClass, ColorSpace::class.java)
                .invoke(null, graphicBuffer, null)
        } else {
            Bitmap::class.java
                .getMethod("createHardwareBitmap", bufferClass)
                .invoke(null, graphicBuffer)
        }
        return bitmap as Bitmap?
    }
}
