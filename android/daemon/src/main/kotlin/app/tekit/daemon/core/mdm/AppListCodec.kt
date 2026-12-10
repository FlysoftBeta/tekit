package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.rootd.RootdProtocol
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/** The decoded upload: the server rows and the packages whose rows the sync never deletes. */
internal data class AppListUpload(val rows: List<MdmAppRow>, val keepPackages: Set<String>)

/**
 * Decoding of the App's gzipped application list. The upload is untrusted input from another
 * process, so it is bounded and validated here and normalised into strict [MdmAppRow] values before
 * the database writer sees it.
 */
internal object AppListCodec {
    /**
     * Each database plan travels to its helper in one tekrootd request, which is capped at
     * [RootdProtocol.MAX_REQUEST]; a list that does not fit is rejected there as BAD_REQUEST.
     */
    const val MAX_ENTRIES = 1024
    const val MAX_COMPRESSED_BYTES = 4 shl 20
    const val MAX_DECOMPRESSED_BYTES = 16 shl 20

    /** Reads the whole upload from [input]; more than [MAX_COMPRESSED_BYTES] is rejected, not truncated. */
    fun read(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size() + read > MAX_COMPRESSED_BYTES) {
                    throw RpcException(
                        ErrorCode.BAD_REQUEST,
                        "the app list upload exceeds $MAX_COMPRESSED_BYTES bytes",
                    )
                }
                output.write(buffer, 0, read)
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read the app list upload: ${failure.describe()}", failure)
        }
        return output.toByteArray()
    }

    fun decode(compressed: ByteArray): AppListUpload {
        val text = decompress(compressed)
        val payload = try {
            WireJson.json.decodeFromString(AppListPayload.serializer(), text)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid app list payload: ${failure.describe()}", failure)
        }
        return validate(payload)
    }

    private fun validate(payload: AppListPayload): AppListUpload {
        if (payload.dataList.size > MAX_ENTRIES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the app list has ${payload.dataList.size} entries, the limit is $MAX_ENTRIES",
            )
        }
        val rows = payload.dataList.mapIndexed { index, entry ->
            if (entry.packageName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "app list entry $index has no package name")
            }
            entry.toRow()
        }
        val duplicate = rows.groupingBy { it.packageName }.eachCount().entries.firstOrNull { it.value > 1 }
        if (duplicate != null) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the app list contains ${duplicate.value} entries for ${duplicate.key}",
            )
        }
        if (payload.keepPackages.size > MAX_ENTRIES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the app list names ${payload.keepPackages.size} kept packages, the limit is $MAX_ENTRIES",
            )
        }
        if (payload.keepPackages.any { it.isBlank() }) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app list names a blank kept package")
        }
        return AppListUpload(rows, payload.keepPackages.toSet())
    }

    private fun decompress(compressed: ByteArray): String {
        if (compressed.isEmpty()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app list upload is empty")
        }
        val output = ByteArrayOutputStream()
        try {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw RpcException(
                            ErrorCode.BAD_REQUEST,
                            "the app list exceeds $MAX_DECOMPRESSED_BYTES bytes after decompression",
                        )
                    }
                    output.write(buffer, 0, read)
                }
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app list is not valid gzip: ${failure.describe()}", failure)
        }
        return output.toString(Charsets.UTF_8.name())
    }
}
