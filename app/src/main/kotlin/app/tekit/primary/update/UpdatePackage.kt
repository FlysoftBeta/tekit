package app.tekit.primary.update

import com.github.luben.zstd.ZstdInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

/**
 * Reads the `app.tekit` APK from the composite release package.
 *
 * The package is `tekit-<versionName>-<versionCode>.tar.zst`: a `tekit/` tar root with `boot/`,
 * `cert/iflytek.pem`, `update/tekit.apk`, `README.txt` and `SHA256SUMS`. A split package is the
 * same zstd byte stream cut into `*.tar.zst.00`, `.01`, ... volumes. The user picks the whole
 * archive or the first volume; when a volume ends inside a zstd frame, [readApk] asks for the next
 * volume the user picked instead of looking at sibling files.
 *
 * Only [APK_ENTRY] is read, as a stream; nothing is written to a file. Every other entry is
 * ignored, and every entry name is checked against absolute paths, `..` segments and backslashes.
 * The APK's package, version and signature are checked by [SelfUpdate] on the stream.
 */
object UpdatePackage {
    /** The only entry read from the package. */
    const val APK_ENTRY = "tekit/update/tekit.apk"

    /** The largest accepted APK; the current release APK is about 293 MB. */
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024

    private val WHOLE_NAME = Regex(""".+\.tar\.zst""", RegexOption.IGNORE_CASE)
    private val VOLUME_NAME = Regex(""".+\.tar\.zst\.(\d{2,3})""", RegexOption.IGNORE_CASE)

    /**
     * Whether [name] is a whole package (`*.tar.zst`) or one of its volumes
     * (`*.tar.zst.00`, ...; the current set uses 2 digits and allows up to 3).
     */
    fun isPackageFile(name: String): Boolean =
        WHOLE_NAME.matches(name) || VOLUME_NAME.matches(name)

    /**
     * Reads [APK_ENTRY] of [selected] and hands it to [consume] as a stream of exactly its bytes.
     *
     * [selected] must be the whole package or the first volume (`.00`). When the selected file
     * ends inside a zstd frame, [nextVolume] is called with the 1-based number of the volume to
     * read next (2 is `.01`) and must return the file the user picked for it; no other file is
     * opened. The rest of the package is read after [consume] returns, so a second [APK_ENTRY] or an
     * unsafe entry name fails the call. [consume] must read the stream to its end.
     *
     * Blocking; call on an IO dispatcher.
     */
    fun <T> readApk(
        selected: File,
        nextVolume: (number: Int) -> File,
        maxApkBytes: Long = MAX_APK_BYTES,
        consume: (InputStream) -> T,
    ): T {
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
                    return readApkEntry(tar, maxApkBytes, consume)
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

    private fun <T> readApkEntry(
        tar: TarArchiveInputStream,
        maxApkBytes: Long,
        consume: (InputStream) -> T,
    ): T {
        var result: Result<T>? = null
        while (true) {
            val entry = tar.nextEntry ?: break
            validateEntryName(entry.name)
            if (entry.isDirectory) continue
            if (entry.name != APK_ENTRY) continue
            if (result != null) {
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
            val counted = CountingInput(tar)
            result = Result.success(consume(counted))
            if (counted.count != entry.size) {
                throw IOException("$APK_ENTRY ended after ${counted.count} of ${entry.size} bytes")
            }
        }
        return result?.getOrThrow() ?: throw IllegalArgumentException("package has no $APK_ENTRY")
    }

    /** Counts what [consume] reads of one tar entry; closing it leaves the tar stream open. */
    private class CountingInput(private val input: InputStream) : InputStream() {
        var count = 0L
            private set

        override fun read(): Int = input.read().also { if (it >= 0) count++ }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            input.read(buffer, offset, length).also { if (it > 0) count += it }

        override fun close() = Unit
    }

    private fun validateEntryName(name: String) {
        if (name.startsWith('/') || name.contains('\\') || name.split('/').any { it == ".." }) {
            throw IllegalArgumentException("package entry is not a safe path: $name")
        }
    }
}
