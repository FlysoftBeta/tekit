package app.tekit.daemon

import android.util.Log

/**
 * Reads a `TaskSnapshot`'s `GraphicBuffer` through the native bridge.
 *
 * Android 9 has no `HardwareBuffer.createFromGraphicBuffer` or `Bitmap.wrapHardwareBuffer`, so the
 * buffer cannot be converted in Java. The native code locks the `GraphicBuffer` and returns ARGB
 * pixels; the caller owns the `Bitmap` and recycles it.
 */
internal object TaskSnapshots {
    private const val TAG = "tekit-daemon-snapshot"

    private val loaded: Boolean = try {
        System.loadLibrary("tekit_snapshot")
        true
    } catch (failure: UnsatisfiedLinkError) {
        Log.e(TAG, "the snapshot native library is unavailable", failure)
        false
    }

    fun decode(graphicBuffer: Any): IntArray? =
        if (loaded) nativeDecode(graphicBuffer) else null

    private external fun nativeDecode(graphicBuffer: Any): IntArray?
}
