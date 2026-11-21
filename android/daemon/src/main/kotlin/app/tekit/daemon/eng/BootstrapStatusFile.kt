package app.tekit.daemon.eng

import app.tekit.protocol.BootstrapStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.WireJson
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.SerializationException

/**
 * Reads and atomically writes the status file the boot installer polls. A partially written file
 * must never be observed, so writes go to a sibling temporary file and are renamed over the target.
 */
internal object BootstrapStatusFile {
    private val path: Path = Paths.get(Endpoints.BOOTSTRAP_STATUS_PATH)

    fun readOrNull(): BootstrapStatus? {
        if (!Files.exists(path)) return null
        return try {
            WireJson.json.decodeFromString(BootstrapStatus.serializer(), String(Files.readAllBytes(path), StandardCharsets.UTF_8))
        } catch (failure: SerializationException) {
            null
        } catch (failure: IOException) {
            null
        }
    }

    fun write(status: BootstrapStatus) {
        val bytes = (WireJson.json.encodeToString(BootstrapStatus.serializer(), status) + "\n")
            .toByteArray(StandardCharsets.UTF_8)
        val parent = path.parent
        Files.createDirectories(parent)
        try {
            val temp = Files.createTempFile(parent, "tekit-bootstrap-status", ".tmp")
            try {
                Files.write(temp, bytes)
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (failure: IOException) {
            // The engineering app (uid 1000) cannot create the temporary sibling file, but the
            // boot installer pre-creates the target with mode 0666. Fall back to writing in place.
            Files.write(
                path,
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
        }
        // The boot installer reads this file as the shell uid.
        path.toFile().setReadable(true, false)
    }
}
