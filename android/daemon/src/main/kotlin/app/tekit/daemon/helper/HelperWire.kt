package app.tekit.daemon.helper

import app.tekit.daemon.core.RootdProtocol
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LauncherAppRow
import app.tekit.protocol.LauncherEnsureResult
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Length-prefixed binary frames between teksystemd and one native database helper. tekrootd forwards
 * the bytes verbatim; the helper is the same static C binary as tekrootd, forked and setuid'ed to
 * the owning package's UID, so it links SQLite directly and never loads an APK.
 */
internal object HelperWire {
    const val MAX_FRAME = 8 shl 20

    const val TYPE_REQUEST = 1
    const val TYPE_REPLY = 2
    const val TYPE_ERROR = 3

    const val OP_LIST_ROWS = 1
    const val OP_SYNC = 2
    const val OP_HIDE_PACKAGE = 3
    const val OP_LAUNCHER_ENSURE = 4
    const val OP_LAUNCHER_REMOVE = 5

    /** Matches the native helper's launcher row cap (`TK_LAUNCHER_MAX_ROWS`). */
    const val MAX_LAUNCHER_ROWS = 2048

    data class ReplyFrame(val id: Int, val body: ByteArray)

    /** Request bodies are built by teksystemd itself, so an oversized one is BAD_REQUEST. */
    fun encodeRequest(id: Int, op: Int, body: ByteArray): ByteArray {
        val payload = ByteArrayOutputStream(body.size + 6)
        DataOutputStream(payload).use { output ->
            output.writeByte(TYPE_REQUEST)
            output.writeInt(id)
            output.writeByte(op)
            output.write(body)
        }
        val bytes = payload.toByteArray()
        if (bytes.size > MAX_FRAME) {
            throw RpcException(ErrorCode.BAD_REQUEST, "helper request of ${bytes.size} bytes exceeds the limit")
        }
        return ByteArrayOutputStream(bytes.size + 4).also { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeInt(bytes.size)
                output.write(bytes)
            }
        }.toByteArray()
    }

    /** Decodes one reply frame; an error frame is turned into [RpcException]. */
    fun decodeReply(frame: ByteArray): ReplyFrame {
        val input = DataInputStream(ByteArrayInputStream(frame))
        val length = input.readInt()
        require(length in 1..MAX_FRAME) { "helper reply length $length is invalid" }
        val payload = ByteArray(length)
        input.readFully(payload)
        if (input.read() != -1) throw IllegalArgumentException("helper reply has trailing bytes")
        val body = DataInputStream(ByteArrayInputStream(payload))
        val type = body.readUnsignedByte()
        val id = body.readInt()
        return when (type) {
            TYPE_REPLY -> ReplyFrame(id, body.readBytes())
            TYPE_ERROR -> {
                val code = RootdProtocol.errorCode(body.readUnsignedShort())
                throw RpcException(code, readString(body))
            }
            else -> throw IllegalArgumentException("unexpected helper frame type $type")
        }
    }

    fun listRowsBody(): ByteArray = ByteArray(0)

    fun parseRows(body: ByteArray): List<MdmAppRow> {
        val input = DataInputStream(ByteArrayInputStream(body))
        val count = input.readInt()
        require(count in 0..MAX_ROWS) { "helper row count $count is invalid" }
        val rows = ArrayList<MdmAppRow>(count)
        repeat(count) { rows += readRow(input) }
        return rows
    }

    fun syncBody(params: SyncParams): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeInt(params.deletePackages.size)
            for (packageName in params.deletePackages) writeString(output, packageName)
            output.writeInt(params.updateRows.size)
            for (row in params.updateRows) writeRow(output, row)
            output.writeInt(params.insertRows.size)
            for (row in params.insertRows) writeRow(output, row)
            val ensure = params.ensureRow
            output.writeByte(if (ensure == null) 0 else 1)
            ensure?.let { writeRow(output, it) }
        }
        return buffer.toByteArray()
    }

    fun parseSyncReply(body: ByteArray): SyncReply {
        val input = DataInputStream(ByteArrayInputStream(body))
        val reply = SyncReply(
            updated = input.readInt(),
            inserted = input.readInt(),
            deleted = input.readInt(),
            total = input.readInt(),
        )
        if (input.read() != -1) throw IllegalArgumentException("sync reply has trailing bytes")
        return reply
    }

    fun hideBody(packageName: String): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { output -> writeString(output, packageName) }
        }.toByteArray()

    fun parseHideReply(body: ByteArray): Int {
        val input = DataInputStream(ByteArrayInputStream(body))
        val updated = input.readInt()
        if (input.read() != -1) throw IllegalArgumentException("hide reply has trailing bytes")
        return updated
    }

    /** One launcher ensure: the login user id, then one `packageName`/`appName` pair per row. */
    fun launcherEnsureBody(userId: String, apps: List<LauncherAppRow>): ByteArray {
        if (apps.size > MAX_LAUNCHER_ROWS) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the launcher app list has ${apps.size} rows, the limit is $MAX_LAUNCHER_ROWS",
            )
        }
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            writeString(output, userId)
            output.writeInt(apps.size)
            for (app in apps) {
                writeString(output, app.packageName)
                writeString(output, app.appName)
            }
        }
        return buffer.toByteArray()
    }

    fun parseLauncherEnsureReply(body: ByteArray): LauncherEnsureResult {
        val input = DataInputStream(ByteArrayInputStream(body))
        val inserted = input.readInt()
        val updated = input.readInt()
        if (input.read() != -1) throw IllegalArgumentException("launcher ensure reply has trailing bytes")
        return LauncherEnsureResult(inserted = inserted, updated = updated)
    }

    fun launcherRemoveBody(packageName: String): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { output -> writeString(output, packageName) }
        }.toByteArray()

    fun parseLauncherRemoveReply(body: ByteArray): Int {
        val input = DataInputStream(ByteArrayInputStream(body))
        val deleted = input.readInt()
        if (input.read() != -1) throw IllegalArgumentException("launcher remove reply has trailing bytes")
        return deleted
    }

    private fun readRow(input: DataInputStream): MdmAppRow = MdmAppRow(
        appId = input.readLong(),
        name = readString(input),
        iconUrl = readString(input),
        packageName = readString(input),
        downloadUrl = readString(input),
        androidSignature = readString(input),
        md5 = readString(input),
        size = input.readLong(),
        versionCode = input.readInt(),
        versionName = readString(input),
        rating = input.readDouble(),
        showHiding = input.readInt(),
        source = input.readInt(),
    )

    private fun writeRow(output: DataOutputStream, row: MdmAppRow) {
        output.writeLong(row.appId)
        writeString(output, row.name)
        writeString(output, row.iconUrl)
        writeString(output, row.packageName)
        writeString(output, row.downloadUrl)
        writeString(output, row.androidSignature)
        writeString(output, row.md5)
        output.writeLong(row.size)
        output.writeInt(row.versionCode)
        writeString(output, row.versionName)
        output.writeDouble(row.rating)
        output.writeInt(row.showHiding)
        output.writeInt(row.source)
    }

    private fun readString(input: DataInputStream): String {
        val length = input.readUnsignedShort()
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun writeString(output: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > 0xffff) {
            throw RpcException(ErrorCode.BAD_REQUEST, "helper string of ${bytes.size} bytes is too long")
        }
        output.writeShort(bytes.size)
        output.write(bytes)
    }

    private const val MAX_ROWS = 20_000
}

/**
 * One incremental database refresh. Rows are compared by `PACKAGE_NAME`: [updateRows] are updated in
 * place, [insertRows] inserted, [deletePackages] removed, and [ensureRow] (tekit's own record) is
 * always updated or inserted.
 */
internal data class SyncParams(
    val deletePackages: List<String>,
    val updateRows: List<MdmAppRow>,
    val insertRows: List<MdmAppRow>,
    val ensureRow: MdmAppRow?,
)

internal data class SyncReply(val updated: Int, val inserted: Int, val deleted: Int, val total: Int)
