package app.tekit.vpn

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.Locale

/** One entry in the mihomo configuration directory tree. [path] is relative to the store root. */
data class ConfigEntry(
    val path: String,
    val name: String,
    val directory: Boolean,
)

/**
 * File management for the mihomo home directory. The editor is intentionally limited to the
 * App's private configuration tree; mihomo's generated `ui/` and cache files are hidden.
 */
class MihomoConfigStore(homeDir: File) {
    val root: File = homeDir.canonicalFile
    private val rootPath = root.toPath()

    fun ensureRoot() {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("could not create $root")
    }

    /** Creates the default profile when the device has none yet. */
    fun ensureProfile() {
        ensureRoot()
        val profile = resolve(PROFILE)
        if (!profile.isFile) writeText(PROFILE, ProfileStore.DEFAULT_PROFILE)
    }

    fun list(directory: String = ""): List<ConfigEntry> {
        val parent = resolve(directory)
        if (!parent.isDirectory) throw IOException("$directory is not a directory")
        return parent.listFiles().orEmpty()
            .asSequence()
            .filter { !Files.isSymbolicLink(it.toPath()) }
            .filter(::visible)
            .filter { it.isDirectory || it.isFile }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
            .map { ConfigEntry(relative(it), it.name, it.isDirectory) }
            .toList()
    }

    fun readText(path: String): String {
        val file = resolve(path)
        if (!file.isFile) throw IOException("$path is not a file")
        if (file.length() > MAX_TEXT_BYTES) {
            throw IOException("$path is larger than ${MAX_TEXT_BYTES / 1024} KiB")
        }
        val bytes = file.readBytes()
        if (bytes.contains(0)) throw IOException("$path is not a text file")
        return decode(bytes)
    }

    fun writeText(path: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) {
            throw IOException("$path is larger than ${MAX_TEXT_BYTES / 1024} KiB")
        }
        val file = resolve(path)
        if (file.isDirectory) throw IOException("$path is a directory")
        val parent = file.parentFile ?: throw IOException("$path has no parent directory")
        if (!parent.isDirectory) throw IOException("$path has no parent directory")
        file.writeAtomically(text)
    }

    fun createFile(path: String) {
        ensureRoot()
        val file = resolve(path)
        require(file.parentFile?.isDirectory == true) { "$path has no parent directory" }
        if (!file.createNewFile()) throw IOException("$path already exists")
    }

    fun createDirectory(path: String) {
        ensureRoot()
        val directory = resolve(path)
        if (!directory.mkdir()) throw IOException("could not create $path")
    }

    /** Renames one entry in place and returns its new relative path. */
    fun rename(path: String, newName: String): String {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == ".." ||
            '/' in trimmed || '\\' in trimmed || '\u0000' in trimmed
        ) {
            throw IllegalArgumentException("invalid name")
        }
        val source = resolve(path)
        if (source == root) throw IllegalArgumentException("cannot rename the root directory")
        if (trimmed == source.name) return relative(source)
        val parent = source.parentFile ?: throw IOException("$path has no parent directory")
        val target = File(parent, trimmed).canonicalFile
        if (!target.toPath().startsWith(rootPath)) throw IllegalArgumentException("invalid name")
        if (target.exists()) throw IOException("$trimmed already exists")
        if (!source.renameTo(target)) throw IOException("could not rename $path")
        return relative(target)
    }

    /** Deletes a file or a directory including its contents. The root itself cannot be deleted. */
    fun delete(path: String) {
        val file = resolve(path)
        if (file == root) throw IllegalArgumentException("cannot delete the root directory")
        if (!file.deleteRecursively()) throw IOException("could not delete $path")
    }

    private fun visible(file: File): Boolean {
        val name = file.name
        if (name.isEmpty() || name.startsWith(".")) return false
        if (name.endsWith(".tmp")) return false
        if (file.parentFile == root && (name == "ui" || name == "cache.db" || name.startsWith("cache.db-"))) {
            return false
        }
        return true
    }

    private fun resolve(path: String): File {
        val raw = path.replace('\\', '/')
        if (raw.startsWith('/')) throw IllegalArgumentException("absolute paths are not allowed")
        val relative = raw.trim('/')
        if (relative.split('/').any { it == ".." }) throw IllegalArgumentException("parent paths are not allowed")
        val canonical = File(root, relative).canonicalFile
        if (!canonical.toPath().startsWith(rootPath)) throw IllegalArgumentException("path escapes the configuration root")
        if (Files.isSymbolicLink(canonical.toPath())) throw IllegalArgumentException("symbolic links are not allowed")
        return canonical
    }

    private fun relative(file: File): String =
        rootPath.relativize(file.toPath()).toString().replace(File.separatorChar, '/')

    private fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (failure: CharacterCodingException) {
        throw IOException("file is not valid UTF-8 text", failure)
    }

    companion object {
        const val PROFILE = ProfileStore.PROFILE
        const val MAX_TEXT_BYTES = 1024 * 1024
    }
}
