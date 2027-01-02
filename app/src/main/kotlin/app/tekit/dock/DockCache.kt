package app.tekit.dock

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "DockCache"

/** A card screen read from the cache, with the tint it was saved with. */
internal data class CachedThumbnail(val image: ImageBitmap, val tint: TileTint, val time: Long)

/** A card icon read from the cache, with the seed and package fingerprint it was saved for. */
internal data class CachedIcon(
    val image: ImageBitmap,
    val seed: Int,
    val fingerprint: Long,
)

@Serializable
internal data class DockThumbnailRecord(
    val version: Int = DockCache.VERSION,
    val time: Long,
    val seed: Int,
    val dark: Boolean? = null,
)

@Serializable
internal data class DockIconRecord(
    val version: Int = DockCache.VERSION,
    val fingerprint: Long,
    val seed: Int,
)

/** The strict JSON sidecars of [DockCache]; a record that does not decode is a cache miss. */
internal object DockCacheCodec {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    fun encode(record: DockThumbnailRecord): String =
        json.encodeToString(DockThumbnailRecord.serializer(), record) + "\n"

    fun encode(record: DockIconRecord): String =
        json.encodeToString(DockIconRecord.serializer(), record) + "\n"

    fun decodeThumbnail(text: String): DockThumbnailRecord? = try {
        json.decodeFromString(DockThumbnailRecord.serializer(), text)
            .takeIf { it.version == DockCache.VERSION }
    } catch (failure: IllegalArgumentException) {
        null
    }

    fun decodeIcon(text: String): DockIconRecord? = try {
        json.decodeFromString(DockIconRecord.serializer(), text)
            .takeIf { it.version == DockCache.VERSION }
    } catch (failure: IllegalArgumentException) {
        null
    }
}

/**
 * The dock's disk cache: one reduced screen per card key and one bitmap per icon key, each with a
 * small JSON sidecar. It lives in credential-encrypted storage beside the dock history and is only
 * used after the first unlock.
 *
 * A hit is only a hint. The controller still reads the live snapshot and re-renders an icon whose
 * package changed; a missing, unreadable or newer-version record is simply a miss.
 */
internal class DockCache(private val root: File) {
    private val thumbs = root.resolve(THUMBNAIL_DIRECTORY)
    private val icons = root.resolve(ICON_DIRECTORY)
    private val lock = Any()

    fun thumbnail(key: String): CachedThumbnail? {
        val stored = try {
            synchronized(lock) {
                val recordFile = thumbnailRecord(key)
                val record = readRecord(recordFile, DockCacheCodec::decodeThumbnail) ?: return null
                val file = thumbnailFile(key)
                val bytes = try {
                    file.readBytes()
                } catch (failure: IOException) {
                    Log.w(TAG, "could not read $file", failure)
                    delete(recordFile, file)
                    return null
                }
                record to bytes
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the thumbnail of $key", failure)
            return null
        }
        val (record, bytes) = stored
        val image = decodeBytes(bytes, THUMBNAIL_MAX_SIDE, Bitmap.Config.RGB_565)
        if (image == null) {
            synchronized(lock) { delete(thumbnailRecord(key), thumbnailFile(key)) }
            return null
        }
        val thumbnail = dockThumbnail(image.asAndroidBitmap(), TileTint(record.seed, record.dark)) ?: return null
        return CachedThumbnail(thumbnail.image, thumbnail.tint, record.time)
    }

    /** Encodes the reduced screen once; the card key and its recent-card mirror share the bytes. */
    fun thumbnailBytes(image: ImageBitmap): ByteArray? =
        compressed(image, Bitmap.CompressFormat.JPEG, THUMBNAIL_QUALITY)

    fun keepThumbnail(key: String, jpeg: ByteArray, time: Long, tint: TileTint) {
        if (jpeg.isEmpty()) return
        synchronized(lock) {
            writeAtomically(thumbnailFile(key), jpeg)
            val record = DockThumbnailRecord(time = time, seed = tint.seed, dark = tint.dark)
            writeAtomically(thumbnailRecord(key), DockCacheCodec.encode(record).toByteArray())
        }
    }

    fun icon(key: String): CachedIcon? {
        val stored = try {
            synchronized(lock) {
                val recordFile = iconRecord(key)
                val record = readRecord(recordFile, DockCacheCodec::decodeIcon) ?: return null
                val file = iconFile(key)
                val bytes = try {
                    file.readBytes()
                } catch (failure: IOException) {
                    Log.w(TAG, "could not read $file", failure)
                    delete(recordFile, file)
                    return null
                }
                record to bytes
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the icon of $key", failure)
            return null
        }
        val (record, bytes) = stored
        val image = decodeBytes(bytes, ICON_MAX_SIDE, Bitmap.Config.ARGB_8888)
        if (image == null) {
            synchronized(lock) { delete(iconRecord(key), iconFile(key)) }
            return null
        }
        return CachedIcon(image, record.seed, record.fingerprint)
    }

    fun keepIcon(key: String, image: ImageBitmap, seed: Int, fingerprint: Long) {
        synchronized(lock) {
            val bytes = pngBytes(image) ?: return
            writeAtomically(iconFile(key), bytes)
            val record = DockIconRecord(fingerprint = fingerprint, seed = seed)
            writeAtomically(iconRecord(key), DockCacheCodec.encode(record).toByteArray())
        }
    }

    /** Drops every screen whose card key is not in [keys]; a write in flight is serialized. */
    fun pruneThumbnails(keys: Set<String>) = prune(thumbs, keys)

    /** Drops every icon whose key is not in [keys]. */
    fun pruneIcons(keys: Set<String>) = prune(icons, keys)

    internal fun thumbnailFile(key: String): File = thumbs.resolve("${dockCacheEntryName(key)}.jpg")

    internal fun iconFile(key: String): File = icons.resolve("${dockCacheEntryName(key)}.png")

    private fun thumbnailRecord(key: String): File = thumbs.resolve("${dockCacheEntryName(key)}.json")

    private fun iconRecord(key: String): File = icons.resolve("${dockCacheEntryName(key)}.json")

    private fun prune(directory: File, keys: Set<String>) {
        try {
            synchronized(lock) {
                val keep = keys.mapTo(HashSet()) { dockCacheEntryName(it) }
                directory.listFiles()?.forEach { file ->
                    if (file.name.substringBeforeLast('.') !in keep) file.delete()
                }
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not prune $directory", failure)
        }
    }

    private fun decodeBytes(bytes: ByteArray, maxSide: Int, config: Bitmap.Config): ImageBitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                inPreferredConfig = config
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > maxSide) {
                    inSampleSize *= 2
                }
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }
    } catch (failure: RuntimeException) {
        Log.w(TAG, "could not decode a cached image", failure)
        null
    }

    private fun pngBytes(image: ImageBitmap): ByteArray? =
        compressed(image, Bitmap.CompressFormat.PNG, 100)

    private fun compressed(image: ImageBitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray? =
        try {
            val bitmap = image.asAndroidBitmap()
            val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            }
            ByteArrayOutputStream().use { out ->
                if (readable != null && readable.compress(format, quality, out)) {
                    out.toByteArray()
                } else {
                    null
                }
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not encode a cache image", failure)
            null
        }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("could not create $parent")
        }
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (failure: IOException) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private inline fun <T> readRecord(file: File, decode: (String) -> T?): T? {
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            Log.w(TAG, "could not read $file", failure)
            return null
        }
        val record = decode(text)
        if (record == null) file.delete()
        return record
    }

    private fun delete(vararg files: File) {
        for (file in files) {
            if (!file.delete() && file.exists()) Log.w(TAG, "could not delete $file")
        }
    }

    companion object {
        const val VERSION = 1

        private const val THUMBNAIL_DIRECTORY = "thumbs"
        private const val ICON_DIRECTORY = "icons"

        /** A cached screen is decoded like a live one; the cache does not raise the cap. */
        private const val THUMBNAIL_MAX_SIDE = 1200

        /** Saved from the already reduced RGB_565 screen, so a hit needs no live-size decode. */
        private const val THUMBNAIL_QUALITY = 90

        /** Icons are stored at their rendered size; this only guards a malformed file. */
        private const val ICON_MAX_SIDE = 512
    }
}

/** A stable, path-safe file name for [key]; the key itself can contain `/` and `$`. */
internal fun dockCacheEntryName(key: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
