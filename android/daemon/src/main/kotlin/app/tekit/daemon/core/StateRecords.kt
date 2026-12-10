package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RecordFormat
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.StoredRecord
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/**
 * One versioned file below `state/` (see `docs/upgrade.md`):
 *
 * - an older version is upgraded; the original bytes are kept as `state/backup/<name>.v<N>` before
 *   the upgraded record replaces the file, so the release that wrote it can come back;
 * - a newer version (this release was rolled back to) is replaced by the
 *   `state/backup/<name>.v<current>` copy the newer release made before upgrading it.
 */
internal class StateRecord<T>(
    private val path: String,
    private val format: RecordFormat<T>,
    private val files: StateFiles,
) {
    private val name = File(path).name

    fun read(): T? {
        val text = readText(File(path)) ?: return null
        return when (val stored = format.decode(text)) {
            is StoredRecord.Current -> stored.value
            is StoredRecord.Upgraded -> {
                files.ensureDirectory(Endpoints.SDCARD_STATE_BACKUP_DIR)
                files.write(backupPath(stored.from), stored.original.toByteArray(Charsets.UTF_8))
                write(stored.value)
                Log.i(TAG, "upgraded $name from version ${stored.from} to ${format.current}")
                stored.value
            }
            is StoredRecord.Newer -> restore(stored.version)
        }
    }

    fun write(value: T) {
        files.write(path, format.encode(value).toByteArray(Charsets.UTF_8))
    }

    private fun restore(newer: Int): T {
        val backup = backupPath(format.current)
        val text = readText(File(backup)) ?: throw RpcException(
            ErrorCode.BAD_REQUEST,
            "$name was written by a newer release (version $newer) and $backup does not exist",
        )
        val value = (format.decode(text) as? StoredRecord.Current)?.value ?: throw RpcException(
            ErrorCode.BAD_REQUEST,
            "$backup is not a version ${format.current} $name",
        )
        write(value)
        Log.i(TAG, "restored $name version ${format.current} from $backup")
        return value
    }

    private fun backupPath(version: Int): String = "${Endpoints.SDCARD_STATE_BACKUP_DIR}/$name.v$version"

    private fun readText(file: File): String? {
        if (!file.isFile) return null
        return try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.describe()}", failure)
        }
    }

    private companion object {
        const val TAG = "teksystemd-state"
    }
}

/** `current/version.json`; part of the frozen upgrade contract, so it is never versioned. */
internal object ManifestCodec {
    fun decode(text: String): ReleaseManifest = try {
        WireJson.json.decodeFromString(ReleaseManifest.serializer(), text)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "invalid version.json: ${failure.describe()}", failure)
    }
}
