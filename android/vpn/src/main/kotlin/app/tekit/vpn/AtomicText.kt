package app.tekit.vpn

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal fun File.readTextIfPresent(): String? = try {
    Files.newBufferedReader(toPath()).use { it.readText() }
} catch (_: NoSuchFileException) {
    null
}

internal fun File.writeAtomically(text: String) {
    val target = toPath().toAbsolutePath()
    val directory = Files.createDirectories(target.parent)
    val temporary = Files.createTempFile(directory, "$name.", ".tmp")
    try {
        FileOutputStream(temporary.toFile()).use { output ->
            output.write(text.toByteArray())
            output.fd.sync()
        }
        Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}
