package app.tekit.daemon.mdm

import android.os.ParcelFileDescriptor
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlinx.serialization.SerializationException

/**
 * Decoding of the App's gzipped application list. The upload comes from another process and is
 * untrusted, so both the compressed and the decompressed sizes are bounded here and the JSON is
 * decoded with the strict [WireJson]; [AppListValidation] then checks every entry. Every violation
 * rejects the whole request with [ErrorCode.BAD_REQUEST] before the catalogue is read or written.
 */
internal object AppListCodec {
    const val MAX_COMPRESSED_BYTES = 4 shl 20
    const val MAX_DECOMPRESSED_BYTES = 16 shl 20

    /**
     * Reads and validates the upload from [fd]. The descriptor itself belongs to the caller; a dup is
     * consumed and closed so the server's close is the only one on the original.
     */
    fun decode(fd: ParcelFileDescriptor): AppListPayload {
        try {
            ParcelFileDescriptor.AutoCloseInputStream(fd.dup()).use { input ->
                return decode(readCompressed(input))
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not read the app list upload: ${failure.describe()}",
                failure,
            )
        }
    }

    fun decode(compressed: ByteArray): AppListPayload {
        val text = decompress(compressed)
        val payload = try {
            WireJson.json.decodeFromString(AppListPayload.serializer(), text)
        } catch (failure: SerializationException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid app list payload: ${failure.describe()}", failure)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid app list payload: ${failure.describe()}", failure)
        }
        return AppListValidation.validate(payload)
    }

    /** Reads the whole compressed upload; anything larger than [MAX_COMPRESSED_BYTES] is rejected. */
    fun readCompressed(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) {
                    break
                }
                total += read
                if (total > MAX_COMPRESSED_BYTES) {
                    throw RpcException(
                        ErrorCode.BAD_REQUEST,
                        "the app list upload exceeds $MAX_COMPRESSED_BYTES compressed bytes",
                    )
                }
                output.write(buffer, 0, read)
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not read the app list upload: ${failure.describe()}",
                failure,
            )
        }
        return output.toByteArray()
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
                    if (read < 0) {
                        break
                    }
                    total += read
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw RpcException(
                            ErrorCode.BAD_REQUEST,
                            "the app list exceeds $MAX_DECOMPRESSED_BYTES decompressed bytes",
                        )
                    }
                    output.write(buffer, 0, read)
                }
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the app list is not valid gzip: ${failure.describe()}",
                failure,
            )
        }
        return output.toString(Charsets.UTF_8.name())
    }
}
