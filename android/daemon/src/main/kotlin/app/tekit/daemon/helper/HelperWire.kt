package app.tekit.daemon.helper

import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.WireJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Length-prefixed JSON frames between teksystemd and one MDM database helper. tekrootd forwards the
 * bytes verbatim; neither side needs to understand the other's DB layout.
 */
internal object HelperWire {
    const val MAX_FRAME = 8 shl 20

    @Serializable
    data class Request(val id: Int, val op: String, val params: JsonElement? = null)

    @Serializable
    data class Reply(
        val id: Int,
        val ok: Boolean,
        val result: JsonElement? = null,
        val code: String? = null,
        val message: String? = null,
    )

    fun read(input: DataInputStream): Request? {
        val first = input.read()
        if (first == -1) return null
        val length = (first shl 24) or (input.readUnsignedShort() shl 8) or input.readUnsignedByte()
        require(length in 1..MAX_FRAME) { "helper frame length $length is invalid" }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return WireJson.json.decodeFromString(Request.serializer(), String(bytes, Charsets.UTF_8))
    }

    fun write(output: DataOutputStream, reply: Reply) {
        val bytes = WireJson.json.encodeToString(Reply.serializer(), reply).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FRAME) { "helper reply of ${bytes.size} bytes exceeds the limit" }
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    fun encodeFrame(request: Request): ByteArray {
        val payload = WireJson.json.encodeToString(Request.serializer(), request).toByteArray(Charsets.UTF_8)
        require(payload.size <= MAX_FRAME) { "helper request of ${payload.size} bytes exceeds the limit" }
        val buffer = ByteArrayOutputStream(payload.size + 4)
        DataOutputStream(buffer).use { output ->
            output.writeInt(payload.size)
            output.write(payload)
        }
        return buffer.toByteArray()
    }

    fun decodeFrame(bytes: ByteArray): Reply {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val first = input.read()
        require(first != -1) { "empty helper reply" }
        val length = (first shl 24) or (input.readUnsignedShort() shl 8) or input.readUnsignedByte()
        require(length in 1..MAX_FRAME) { "helper reply length $length is invalid" }
        val payload = ByteArray(length)
        input.readFully(payload)
        if (input.read() != -1) throw IllegalArgumentException("helper reply has trailing bytes")
        return WireJson.json.decodeFromString(Reply.serializer(), String(payload, Charsets.UTF_8))
    }

    fun stream(input: InputStream, output: OutputStream): Pair<DataInputStream, DataOutputStream> =
        DataInputStream(input.buffered()) to DataOutputStream(output.buffered())
}

// --- operation payloads -----------------------------------------------------------------------

@Serializable data class PingParams(val unused: Int = 0)

@Serializable data class PingReply(val pid: Int, val uid: Int)

@Serializable data class RowParams(val row: MdmAppRow)

@Serializable data class RowIdReply(val rowId: Long)

@Serializable data class PackageParams(val packageName: String)

@Serializable data class DeletedReply(val deleted: Int)

@Serializable data class PackagesReply(val packages: List<String>)

@Serializable data class RowsReply(val rows: List<MdmAppRow>)

@Serializable data class ReplaceParams(val rows: List<MdmAppRow>)

@Serializable data class ReplaceReply(val rows: Int)

@Serializable data class HideReply(val updated: Int)

@Serializable
data class SyncParams(
    val deleteIds: List<Long>,
    val insertRows: List<MdmAppRow>,
    val ensureRow: MdmAppRow?,
)

@Serializable data class SyncReply(val inserted: Int, val deleted: Int, val total: Int)
