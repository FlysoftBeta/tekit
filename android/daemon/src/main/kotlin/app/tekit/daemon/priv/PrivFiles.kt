package app.tekit.daemon.priv

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Methods
import app.tekit.protocol.ReadFileParams
import app.tekit.protocol.ReadFileResult
import app.tekit.protocol.RpcException
import app.tekit.protocol.WriteFileParams
import app.tekit.protocol.WriteFileResult
import app.tekit.protocol.encodeJson
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * File access of a cmdsrvpriv. The process runs as the target package but keeps the SELinux
 * domain it was started in, which allows reading and overwriting files that already exist and
 * forbids creating or listing anything. That is exactly the surface exposed here: no mkdir, no
 * O_CREAT, no directory listing.
 */
internal object PrivFiles {
    private const val MAX_READ_BYTES = 512 * 1024
    private const val FILE_MODE = 0b110_110_110

    fun write(params: WriteFileParams): WriteFileResult {
        val path = absolutePath(params.path)
        val bytes = params.content.toByteArray(Charsets.UTF_8)
        fileOperation(path, missingIsNotFound = true) {
            withFile(path, OsConstants.O_WRONLY or OsConstants.O_TRUNC) { fd ->
                FileOutputStream(fd).run {
                    write(bytes)
                    flush()
                }
            }
        }
        return WriteFileResult(params.path, bytes.size.toLong())
    }

    fun read(params: ReadFileParams): ReadFileResult {
        val path = absolutePath(params.path)
        val content = fileOperation(path, missingIsNotFound = true) {
            withFile(path, OsConstants.O_RDONLY) { fd -> readUtf8(fd, path) }
        }
        val result = ReadFileResult(params.path, content)
        // Escaped JSON can exceed the frame limit even when the file fits the read limit.
        val response = Frame.Response(Long.MIN_VALUE, encodeJson(Methods.PrivReadFile.result, result))
        if (FrameCodec.encode(response).toByteArray(Charsets.UTF_8).size > FrameCodec.MAX_FRAME_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "encoded response exceeds the frame limit")
        }
        return result
    }

    private fun readUtf8(fd: FileDescriptor, path: Path): String {
        if (Os.fstat(fd).st_size > MAX_READ_BYTES) throw readLimit(path)
        val bytes = ByteArray(MAX_READ_BYTES + 1)
        val input = FileInputStream(fd)
        var length = 0
        while (length < bytes.size) {
            val count = input.read(bytes, length, bytes.size - length)
            if (count == -1) break
            length += count
        }
        if (length > MAX_READ_BYTES) throw readLimit(path)
        return String(bytes, 0, length, Charsets.UTF_8)
    }

    private fun readLimit(path: Path) = RpcException(ErrorCode.BAD_REQUEST, "$path exceeds 512 KiB")

    private fun absolutePath(value: String): Path {
        val path = try {
            Paths.get(value)
        } catch (failure: InvalidPathException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid path", failure)
        }
        if (!path.isAbsolute) throw RpcException(ErrorCode.BAD_REQUEST, "path must be absolute")
        return path
    }

    private inline fun <T> withFile(path: Path, flags: Int, operation: (FileDescriptor) -> T): T {
        // Android's NIO provider discards the errno for EPERM when opening a path.
        val fd = Os.open(path.toString(), flags or OsConstants.O_CLOEXEC, FILE_MODE)
        return Closeable { Os.close(fd) }.use { operation(fd) }
    }

    private inline fun <T> fileOperation(path: Path, missingIsNotFound: Boolean = false, operation: () -> T): T {
        try {
            return operation()
        } catch (failure: IOException) {
            val code = when (failure) {
                is AccessDeniedException -> ErrorCode.PERMISSION_DENIED
                is NoSuchFileException -> if (missingIsNotFound) ErrorCode.NOT_FOUND else ErrorCode.IO_ERROR
                else -> errnoCode(failure.cause as? ErrnoException, missingIsNotFound)
            }
            throw RpcException(code, "$path: ${failure.message}", failure)
        } catch (failure: ErrnoException) {
            throw RpcException(errnoCode(failure, missingIsNotFound), "$path: ${failure.message}", failure)
        }
    }

    private fun errnoCode(failure: ErrnoException?, missingIsNotFound: Boolean): ErrorCode = when (failure?.errno) {
        OsConstants.EACCES, OsConstants.EPERM -> ErrorCode.PERMISSION_DENIED
        OsConstants.ENOENT -> if (missingIsNotFound) ErrorCode.NOT_FOUND else ErrorCode.IO_ERROR
        else -> ErrorCode.IO_ERROR
    }
}
