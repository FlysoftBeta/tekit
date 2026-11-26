package app.tekit.daemon.systemd

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Binary frames between teksystemd and tekrootd. The C side implements the same layout; ops that
 * carry large blobs (files, helper replies) use the same frame as everything else.
 */
internal object RootdProtocol {
    const val VERSION = 2
    /** Inbound requests are capped at 1 MiB by tekrootd; responses may carry a 4 MiB file. */
    const val MAX_FRAME = (8 shl 20) + 4096

    const val HELLO = 1
    const val HELLO_ACK = 2
    const val REQUEST = 3
    const val RESPONSE = 4
    const val ERROR = 5
    const val EVENT = 6

    const val OP_PING = 0
    const val OP_OPEN_HELPER = 1
    const val OP_CLOSE_HELPER = 2
    const val OP_LIST_HELPERS = 3
    const val OP_FORWARD = 4
    const val OP_FILE = 5
    const val OP_ROOT = 6
    const val OP_RESPAWN_SYSTEMD = 7
    const val OP_SHUTDOWN = 8

    const val HELPER_FILED = 0
    const val HELPER_STORE = 1
    const val HELPER_SERVICE = 2

    const val FILE_WRITE = 0
    const val FILE_READ = 1
    const val FILE_MKDIR = 2
    const val FILE_RENAME = 3
    const val FILE_REMOVE = 4
    const val FILE_CHMOD = 5
    const val FILE_STAT = 6

    const val ROOT_SETTINGS_PUT_SECURE = 0
    const val ROOT_APPOPS_SET = 1
    const val ROOT_START_APP = 2
    const val ROOT_READ_FILE_AS_UID = 3
    const val ROOT_REBOOT = 4

    const val EVENT_HELPER_EXIT = 1

    fun read(input: DataInputStream): Frame {
        val length = try {
            input.readInt()
        } catch (failure: java.io.EOFException) {
            throw RpcException(ErrorCode.DISCONNECTED, "tekrootd closed the link", failure)
        }
        if (length <= 0 || length > MAX_FRAME) {
            throw RpcException(ErrorCode.PROTOCOL, "tekrootd frame length $length is invalid")
        }
        val payload = ByteArray(length)
        input.readFully(payload)
        val reader = Reader(payload)
        return Frame(reader.u8(), reader)
    }

    fun writeHello(output: DataOutputStream, token: String, pid: Int, uid: Int) {
        val payload = ByteArrayOutputStream()
        val data = DataOutputStream(payload)
        data.writeByte(HELLO)
        data.writeShort(VERSION)
        Writer(data).apply {
            string(token)
            u32(pid)
            u32(uid)
        }
        data.flush()
        writePayload(output, payload.toByteArray())
    }

    fun writeRequest(output: DataOutputStream, id: Int, op: Int, body: Writer.() -> Unit) {
        val payload = ByteArrayOutputStream()
        val data = DataOutputStream(payload)
        data.writeByte(REQUEST)
        Writer(data).apply {
            u32(id)
            u8(op)
            body()
        }
        data.flush()
        writePayload(output, payload.toByteArray())
    }

    fun writePayload(output: DataOutputStream, payload: ByteArray) {
        if (payload.size > MAX_FRAME) {
            throw RpcException(ErrorCode.BAD_REQUEST, "frame of ${payload.size} bytes exceeds the limit")
        }
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    fun errorCode(code: ErrorCode): Int = when (code) {
        ErrorCode.UNAVAILABLE -> 1
        ErrorCode.BAD_REQUEST -> 2
        ErrorCode.UNKNOWN_METHOD -> 3
        ErrorCode.NOT_FOUND -> 4
        ErrorCode.PERMISSION_DENIED -> 5
        ErrorCode.PROTOCOL -> 6
        ErrorCode.TIMEOUT -> 7
        ErrorCode.DISCONNECTED -> 8
        ErrorCode.IO_ERROR -> 9
        ErrorCode.INTERNAL -> 10
    }

    fun errorCode(code: Int): ErrorCode = when (code) {
        1 -> ErrorCode.UNAVAILABLE
        2 -> ErrorCode.BAD_REQUEST
        3 -> ErrorCode.UNKNOWN_METHOD
        4 -> ErrorCode.NOT_FOUND
        5 -> ErrorCode.PERMISSION_DENIED
        6 -> ErrorCode.PROTOCOL
        7 -> ErrorCode.TIMEOUT
        8 -> ErrorCode.DISCONNECTED
        9 -> ErrorCode.IO_ERROR
        else -> ErrorCode.INTERNAL
    }
}

internal class Frame(val type: Int, val reader: Reader)

internal class Writer(private val output: DataOutputStream) {
    fun u8(value: Int) = output.writeByte(value)
    fun u16(value: Int) = output.writeShort(value)
    fun u32(value: Int) = output.writeInt(value)
    fun u64(value: Long) = output.writeLong(value)

    fun string(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > 0xffff) throw RpcException(ErrorCode.BAD_REQUEST, "string is too long")
        output.writeShort(bytes.size)
        output.write(bytes)
    }

    fun blob(value: ByteArray) {
        output.writeInt(value.size)
        output.write(value)
    }
}

internal class Reader(private val data: ByteArray) {
    private val input = DataInputStream(ByteArrayInputStream(data))

    fun u8(): Int = input.readUnsignedByte()
    fun u16(): Int = input.readUnsignedShort()
    fun u32(): Int = input.readInt()
    fun u64(): Long = input.readLong()

    fun string(): String {
        val length = input.readUnsignedShort()
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return bytes.toString(Charsets.UTF_8)
    }

    fun blob(): ByteArray {
        val length = input.readInt()
        if (length < 0 || length > RootdProtocol.MAX_FRAME) {
            throw RpcException(ErrorCode.PROTOCOL, "blob length $length is invalid")
        }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return bytes
    }

    fun requireEnd() {
        if (input.available() != 0) {
            throw RpcException(ErrorCode.PROTOCOL, "frame has trailing bytes")
        }
    }
}

internal fun errorFrom(reader: Reader): RpcException {
    val code = RootdProtocol.errorCode(reader.u16())
    return RpcException(code, reader.string())
}

internal fun bodyPayload(build: Writer.() -> Unit): ByteArray {
    val payload = ByteArrayOutputStream()
    val output = DataOutputStream(payload)
    Writer(output).build()
    output.flush()
    return payload.toByteArray()
}
