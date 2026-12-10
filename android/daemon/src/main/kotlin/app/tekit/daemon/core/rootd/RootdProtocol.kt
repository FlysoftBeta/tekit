package app.tekit.daemon.core.rootd

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Binary frames between teksystemd and tekrootd. The C side implements the same layout; ops that
 * carry large blobs (files, helper frames) use the same frame as everything else.
 */
internal object RootdProtocol {
    const val VERSION = 4

    /** tekrootd rejects inbound frames above 1 MiB; replies may carry an 8 MiB helper result. */
    const val MAX_REQUEST = 1 shl 20
    const val MAX_RESPONSE = 8 shl 20

    /**
     * How long one request waits for its reply once it is on the wire. tekrootd handles requests
     * one at a time and answers each within `TK_OPEN_HELPER_TIMEOUT_MS + TK_HELPER_TIMEOUT_MS`
     * (proto.h); a link that misses this bound is treated as hung.
     */
    const val REPLY_TIMEOUT_MS = 40_000L

    /** tekrootd exits after this long without a controller; mirrors `TK_NO_CONTROLLER_EXIT_MS`. */
    const val NO_CONTROLLER_EXIT_MS = 60_000L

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
    const val OP_SHUTDOWN = 6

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
    const val FILE_EXCHANGE = 7

    const val EVENT_HELPER_EXIT = 1

    /** Reads one frame; end of stream becomes DISCONNECTED, a malformed frame PROTOCOL. */
    fun read(input: DataInputStream): Frame {
        val payload = try {
            val length = input.readInt()
            if (length <= 0 || length > MAX_RESPONSE) {
                throw RpcException(ErrorCode.PROTOCOL, "tekrootd frame length $length is invalid")
            }
            ByteArray(length).also(input::readFully)
        } catch (failure: EOFException) {
            throw RpcException(ErrorCode.DISCONNECTED, "tekrootd closed the link", failure)
        }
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
        if (payload.size > MAX_REQUEST) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "tekrootd request of ${payload.size} bytes exceeds the ${MAX_REQUEST} byte frame limit",
            )
        }
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    /** Error codes of tekrootd and its helpers; keep this order in sync with `proto.h`. */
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

/** Decodes one frame body; a truncated body is a protocol violation by tekrootd. */
internal class Reader(data: ByteArray) {
    private val input = DataInputStream(ByteArrayInputStream(data))

    fun u8(): Int = field { input.readUnsignedByte() }
    fun u16(): Int = field { input.readUnsignedShort() }
    fun u32(): Int = field { input.readInt() }
    fun u64(): Long = field { input.readLong() }

    fun string(): String = field {
        val bytes = ByteArray(input.readUnsignedShort())
        input.readFully(bytes)
        bytes.toString(Charsets.UTF_8)
    }

    fun blob(): ByteArray = field {
        val length = input.readInt()
        if (length < 0 || length > RootdProtocol.MAX_RESPONSE) {
            throw RpcException(ErrorCode.PROTOCOL, "blob length $length is invalid")
        }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        bytes
    }

    private inline fun <T> field(read: () -> T): T = try {
        read()
    } catch (failure: EOFException) {
        throw RpcException(ErrorCode.PROTOCOL, "tekrootd frame is truncated", failure)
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
