package app.tekit.daemon.mdm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.builtins.ListSerializer

/**
 * The dehydrate-to-hydrate catalogue snapshot on shared storage.
 *
 * It contains only the retained `APP_INFO` rows; no App configuration, policy or permission data.
 * Writes go to a sibling temporary file, are flushed and fsynced, then atomically replaced. The
 * snapshot is a recovery hint for the boot-launched hydrate daemon, never authoritative MDM data.
 */
internal object HydrationCatalogueFile {
    const val PATH = "/sdcard/tekit/hydration-catalogue.json"
    private const val TEMP_SUFFIX = ".tmp"
    private val serializer = ListSerializer(MdmRow.serializer())

    /** Writes [rows] atomically; throws [RpcException] without replacing a previous snapshot on failure. */
    fun write(rows: List<MdmRow>) {
        val target = File(PATH)
        val parent = target.parentFile
            ?: throw RpcException(ErrorCode.IO_ERROR, "the hydration catalogue path has no parent: $PATH")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not create the hydration catalogue directory ${parent.absolutePath}",
            )
        }
        val temporary = File(parent, target.name + TEMP_SUFFIX)
        try {
            val bytes = WireJson.json.encodeToString(serializer, rows).toByteArray(Charsets.UTF_8)
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            if (!temporary.renameTo(target)) {
                try {
                    Files.move(
                        temporary.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (failure: Exception) {
                    throw RpcException(
                        ErrorCode.IO_ERROR,
                        "could not replace $PATH: ${failure.describe()}",
                        failure,
                    )
                }
            }
            // Best effort: the snapshot carries only catalogue rows, not App secrets.
            try {
                target.setReadable(true, true)
                target.setWritable(true, true)
            } catch (_: Exception) {
                // The volume may not support owner-only modes; the write itself succeeded.
            }
        } catch (failure: Exception) {
            temporary.delete()
            if (failure is RpcException) throw failure
            throw RpcException(ErrorCode.IO_ERROR, "could not write $PATH: ${failure.describe()}", failure)
        }
    }

    /**
     * Reads the snapshot; null when no snapshot exists. A malformed file throws [RpcException] so
     * the caller can record the failure instead of treating it as an empty catalogue.
     */
    fun read(): List<MdmRow>? {
        val file = File(PATH)
        if (!file.isFile) return null
        return try {
            WireJson.json.decodeFromString(serializer, file.readText(Charsets.UTF_8))
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read $PATH: ${failure.describe()}", failure)
        }
    }

    /**
     * Deletes the snapshot. Returns false when the file exists and could not be removed; a missing
     * file is already deleted.
     */
    fun delete(): Boolean {
        val file = File(PATH)
        if (!file.exists()) return true
        return file.delete()
    }
}
