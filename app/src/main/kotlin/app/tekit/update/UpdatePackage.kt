package app.tekit.update

import android.content.Context
import android.util.Log
import app.tekit.protocol.UpdateToken
import com.github.luben.zstd.ZstdInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

/**
 * Extracts the `app.tekit` APK from the composite release package.
 *
 * The package is `tekit-<versionName>-<versionCode>.tar.zst`: a `tekit/` tar root with `boot/`,
 * `cert/iflytek.pem`, `update/tekit.apk`, `README.txt` and `SHA256SUMS`. A split package is the
 * same zstd byte stream cut into `*.tar.zst.00`, `.01`, ... volumes. The user picks the whole
 * archive or the first volume; when a volume ends inside a zstd frame, [streamApk] asks
 * [nextVolume] for the next volume the user picked instead of looking at sibling files.
 *
 * Only [APK_ENTRY] is extracted; every other entry is ignored, and every entry name is checked
 * against absolute paths, `..` segments and backslashes. The daemon verifies the staged APK.
 */
object UpdatePackage {
    /** The only file extracted from the package. */
    const val APK_ENTRY = "tekit/update/tekit.apk"

    private val WHOLE_NAME = Regex(""".+\.tar\.zst""", RegexOption.IGNORE_CASE)
    private val VOLUME_NAME = Regex(""".+\.tar\.zst\.(\d{2,3})""", RegexOption.IGNORE_CASE)
    private val CACHED_APK_NAME = Regex("""(?:package--?\d+|[0-9a-fA-F]{32})\.apk""")

    internal fun cacheDirectory(context: Context): File = File(context.cacheDir, "self-update")

    /** Removes the staging files used by older App builds after an upgrade. */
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

    /** Writes the APK into the caller's stream and checks the complete tar before returning. */
    internal fun streamApk(
        selected: File,
        output: OutputStream,
        nextVolume: (number: Int) -> File,
        maxApkBytes: Long = UpdateToken.MAX_APK_BYTES,
    ) {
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
        VolumeInputStream(selected, split = volume != null, nextVolume).use { source ->
            ZstdInputStream(source).apply { setContinuous(true) }.use { zstd ->
                TarArchiveInputStream(zstd).use { tar ->
                    extractApkEntry(tar, output, maxApkBytes)
                }
            }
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
        output: OutputStream,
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
            writeEntry(tar, output, entry.size, maxApkBytes)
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
        output: OutputStream,
        declaredSize: Long,
        maxApkBytes: Long,
    ) {
        var total = 0L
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
        if (total != declaredSize) {
            throw IOException("$APK_ENTRY ended after $total of $declaredSize bytes")
        }
    }
}
