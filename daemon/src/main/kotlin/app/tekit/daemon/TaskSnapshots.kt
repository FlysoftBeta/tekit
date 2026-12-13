package app.tekit.daemon

import android.util.Log
import java.io.File

/**
 * Reads a `TaskSnapshot`'s `GraphicBuffer` through the native bridge.
 *
 * Android 9 has no `HardwareBuffer.createFromGraphicBuffer` or `Bitmap.wrapHardwareBuffer`, so the
 * buffer cannot be converted in Java. The native code locks the `GraphicBuffer` and returns ARGB
 * pixels; the caller owns the `Bitmap` and recycles it.
 *
 * `app_process` gets a class loader whose native library directories are the system ones, not the
 * APK's extracted `lib/<abi>` directory. The App therefore supplies the latter through the bridge
 * and the library is loaded by absolute path.
 */
internal object TaskSnapshots {
    private const val TAG = "tekit-daemon-snapshot"
    private const val LIBRARY = "libtekit_snapshot.so"

    @Volatile
    private var loaded = false

    fun ensureLoaded(sourceDir: String?, nativeLibraryDir: String?, primaryAbi: String?): Boolean {
        if (loaded) {
            return true
        }
        synchronized(this) {
            if (loaded) {
                return true
            }
            val extracted = nativeLibraryDir?.takeIf(String::isNotBlank)
                ?.let { File(it, LIBRARY) }
            if (extracted != null && extracted.isFile) {
                if (load(extracted.absolutePath)) {
                    return true
                }
            }
            val apk = sourceDir?.takeIf(String::isNotBlank)
            val abi = primaryAbi?.takeIf(String::isNotBlank)
            if (apk != null && abi != null) {
                // The release keeps native libraries uncompressed in the APK. The linker accepts
                // the apk!/lib/<abi>/<name>.so form even when the file is not extracted.
                if (load("$apk!/lib/$abi/$LIBRARY")) {
                    return true
                }
            }
            Log.e(TAG, "$LIBRARY is unavailable; nativeLibraryDir=$nativeLibraryDir abi=$primaryAbi")
            return false
        }
    }

    private fun load(path: String): Boolean = try {
        System.load(path)
        loaded = true
        true
    } catch (failure: UnsatisfiedLinkError) {
        Log.e(TAG, "could not load $path", failure)
        false
    } catch (failure: SecurityException) {
        Log.e(TAG, "not allowed to load $path", failure)
        false
    }

    fun decode(graphicBuffer: Any): IntArray? =
        if (loaded) nativeDecode(graphicBuffer) else null

    private external fun nativeDecode(graphicBuffer: Any): IntArray?
}
