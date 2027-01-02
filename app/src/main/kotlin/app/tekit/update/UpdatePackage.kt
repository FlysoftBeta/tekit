package app.tekit.update

import android.content.Context
import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

/**
 * Extracts the `app.tekit` APK from the composite release package.
 *
 * The package is `tekit-<versionName>-<versionCode>.tar.zst`: a `tekit/` tar root with `boot/`,
 * `cert/iflytek.pem`, `update/tekit.apk`, `README.txt` and `SHA256SUMS`. A split package is the
 * same zstd byte stream cut into `*.tar.zst.00`, `.01`, ... volumes. The user picks the whole
 * archive or the first volume; when a volume ends inside a zstd frame, [extractApk] asks
 * [nextVolume] for the next volume the user picked instead of looking at sibling files.
 *
 * Only [APK_ENTRY] is extracted; every other entry is ignored, and every entry name is checked
 * against absolute paths, `..` segments and backslashes. The APK's package, version and signature
 * are checked by [SelfUpdate.inspect] after extraction.
 */
object UpdatePackage {
    /** The only file extracted from the package. */
    const val APK_ENTRY = "tekit/update/tekit.apk"

    /** The largest accepted APK; the current release APK is about 293 MB. */
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024

    private val WHOLE_NAME = Regex(""".+\.tar\.zst""", RegexOption.IGNORE_CASE)
    private val VOLUME_NAME = Regex(""".+\.tar\.zst\.(\d{2,3})""", RegexOption.IGNORE_CASE)
    private val CACHED_APK_NAME = Regex("""(?:package--?\d+|[0-9a-fA-F]{32})\.apk""")

    internal fun cacheDirectory(context: Context): File = File(context.cacheDir, "self-update")

    /** Runs before this process stages an update. Any matching file belongs to an exited process. */
    internal fun clearAbandonedApks(directory: File) {
        directory.listFiles()?.forEach { file ->
            if (CACHED_APK_NAME.matches(file.name) && file.isFile && !file.delete()) {
                Log.w("SelfUpdate", "could not delete abandoned update APK ${file.name}")
            }
        }
    }

    /**
     * Whether [name] is a whole package (`*.tar.zst`) or one of its volumes
     * (`*.tar.zst.00`, ...; the current set uses 2 digits and allows up to 3).
     */
    fun isPackageFile(name: String): Boolean =
        WHOLE_NAME.matches(name) || VOLUME_NAME.matches(name)

    /**
     * Extracts [APK_ENTRY] from [selected] into `cache/self-update`.
     *
     * [selected] must be the whole package or the first volume (`.00`). When the selected file
     * ends inside a zstd frame, [nextVolume] is called with the 1-based number of the volume to
     * read next (2 is `.01`) and must return the file the user picked for it; no other file is
     * opened. The returned file belongs to the caller, which must delete it.
     *
     * Blocking; call on an IO dispatcher.
     */
    fun extractApk(
        context: Context,
        selected: File,
        nextVolume: (number: Int) -> File,
    ): File = extractPackage(selected, cacheDirectory(context), nextVolume)

    /** The directory-based form of [extractApk]; [maxApkBytes] keeps the size limit testable. */
    internal fun extractPackage(
        selected: File,
        directory: File,
        nextVolume: (number: Int) -> File,
        maxApkBytes: Long = MAX_APK_BYTES,
    ): File {
        if (!selected.isFile) {
            throw IllegalArgumentException("${selected.path} is not a readable file")
        }
        val volume = volumeIndex(selected.name)
        if (volume != null && volume != 0) {
            throw IllegalArgumentException(
                "${selected.name} is volume ${volume + 1}; start with the whole package or " +
                    "the first volume ${firstVolumeName(selected.name)}",
            )
        }
        if (volume == null && !WHOLE_NAME.matches(selected.name)) {
            throw IllegalArgumentException("${selected.name} is not a tekit update package")
        }
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("cannot create the self-update cache $directory")
        }
        val target = File.createTempFile("package-", ".apk", directory)
        try {
            val source = VolumeInputStream(selected, split = volume != null, nextVolume)
            source.use {
                ZstdInputStream(it).apply { setContinuous(true) }.use { zstd ->
                    TarArchiveInputStream(zstd).use { tar ->
                        extractApkEntry(tar, target, maxApkBytes)
                    }
                }
            }
            return target
        } catch (failure: Exception) {
            target.delete()
            throw failure
        } catch (failure: Error) {
            target.delete()
            throw failure
        }
    }

    /** The index of a volume name (`foo.tar.zst.01` is 1), or null for a whole package. */
    internal fun volumeIndex(name: String): Int? =
        VOLUME_NAME.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()

    /** The first volume name of the same width as [name], for messages. */
    private fun firstVolumeName(name: String): String {
        val suffix = name.substringAfterLast('.')
        return name.substringBeforeLast('.') + "." + "0".padStart(suffix.length, '0')
    }

    private fun extractApkEntry(
        tar: TarArchiveInputStream,
        target: File,
        maxApkBytes: Long,
    ) {
        var found = false
        while (true) {
            val entry = tar.nextEntry ?: break
            validateEntryName(entry.name)
            if (entry.isDirectory) continue
            if (entry.name != APK_ENTRY) continue
            if (found) {
                throw IllegalArgumentException("package contains $APK_ENTRY more than once")
            }
            if (entry.size <= 0L) {
                throw IllegalArgumentException("$APK_ENTRY is empty")
            }
            if (entry.size > maxApkBytes) {
                throw IllegalArgumentException(
                    "$APK_ENTRY is ${entry.size} bytes, above the $maxApkBytes-byte limit",
                )
            }
            writeEntry(tar, target, entry.size, maxApkBytes)
            found = true
        }
        if (!found) {
            throw IllegalArgumentException("package has no $APK_ENTRY")
        }
    }

    private fun validateEntryName(name: String) {
        if (name.startsWith('/') || name.contains('\\') || name.split('/').any { it == ".." }) {
            throw IllegalArgumentException("package entry is not a safe path: $name")
        }
    }

    private fun writeEntry(
        input: InputStream,
        target: File,
        declaredSize: Long,
        maxApkBytes: Long,
    ) {
        var total = 0L
        target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxApkBytes) {
                    throw IllegalArgumentException(
                        "$APK_ENTRY exceeds the $maxApkBytes-byte limit",
                    )
                }
                output.write(buffer, 0, read)
            }
        }
        if (total != declaredSize) {
            throw IOException("$APK_ENTRY ended after $total of $declaredSize bytes")
        }
    }
}
