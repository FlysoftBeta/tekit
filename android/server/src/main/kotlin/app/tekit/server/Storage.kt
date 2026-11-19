package app.tekit.server

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Replaces [path] with [text] without exposing a partially written file. */
internal fun writeAtomically(path: Path, text: String) {
    Files.createDirectories(path.parent)
    val tmp = Files.createTempFile(path.parent, path.fileName.toString(), ".tmp")
    try {
        Files.writeString(tmp, text, StandardCharsets.UTF_8)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(tmp)
    }
}

private const val HEX_DIGITS = "0123456789abcdef"

internal fun toHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val value = bytes[i].toInt() and 0xff
        chars[i * 2] = HEX_DIGITS[value ushr 4]
        chars[i * 2 + 1] = HEX_DIGITS[value and 0x0f]
    }
    return String(chars)
}
