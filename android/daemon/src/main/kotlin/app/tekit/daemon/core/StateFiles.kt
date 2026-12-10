package app.tekit.daemon.core

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Writes below `state/`. The installer creates the directory world-writable, so teksystemd (uid
 * 1000) and tekadbd (shell) both write it directly, before tekrootd exists.
 *
 * Every file is written to a temporary name, synced and renamed, so a crash never leaves a torn
 * record. Modes are set explicitly instead of inheriting the launcher's umask: the installer reads
 * the records as shell and replaces them, and the other daemon role must be able to do the same.
 */
internal class StateFiles {
    fun write(path: String, bytes: ByteArray) {
        val temporary = File("$path.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Os.chmod(temporary.path, FILE_MODE)
            Os.rename(temporary.path, path)
            syncDirectory(File(path).parentFile ?: throw IOException("$path has no parent"))
        } catch (failure: IOException) {
            temporary.delete()
            throw RpcException(ErrorCode.IO_ERROR, "could not write $path: ${failure.describe()}", failure)
        } catch (failure: ErrnoException) {
            temporary.delete()
            throw errnoFailure("could not write $path", failure)
        }
    }

    /** Copies [source] to [path] through a temporary name, so [path] is either the old file or the whole new one. */
    fun copyFile(source: String, path: String) {
        val temporary = File("$path.tmp")
        try {
            File(source).inputStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            Os.chmod(temporary.path, FILE_MODE)
            Os.rename(temporary.path, path)
            syncDirectory(File(path).parentFile ?: throw IOException("$path has no parent"))
        } catch (failure: IOException) {
            temporary.delete()
            throw RpcException(ErrorCode.IO_ERROR, "could not copy $source to $path: ${failure.describe()}", failure)
        } catch (failure: ErrnoException) {
            temporary.delete()
            throw errnoFailure("could not copy $source to $path", failure)
        }
    }

    /** Removes one file; a file that is already gone counts as removed. */
    fun remove(path: String) {
        try {
            Os.remove(path)
        } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.ENOENT) throw errnoFailure("could not remove $path", failure)
        }
    }

    /** Removes [path] and everything below it without following symlinks; a path that is already gone counts as removed. */
    fun removeTree(path: String) {
        val stat = try {
            Os.lstat(path)
        } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.ENOENT) return
            throw errnoFailure("could not inspect $path", failure)
        }
        if (OsConstants.S_ISDIR(stat.st_mode)) {
            val children = File(path).list()
                ?: throw RpcException(ErrorCode.IO_ERROR, "could not list $path")
            for (child in children) removeTree("$path/$child")
            try {
                Os.remove(path)
            } catch (failure: ErrnoException) {
                if (failure.errno != OsConstants.ENOENT) throw errnoFailure("could not remove $path", failure)
            }
        } else {
            remove(path)
        }
    }

    /** Creates [path] world-writable like the rest of the deployment directory. */
    fun ensureDirectory(path: String) {
        val directory = File(path)
        if (directory.isDirectory) return
        try {
            Os.mkdir(path, DIRECTORY_MODE)
            Os.chmod(path, DIRECTORY_MODE)
        } catch (failure: ErrnoException) {
            // Another writer may have created it between the check and the mkdir.
            if (failure.errno != OsConstants.EEXIST || !directory.isDirectory) {
                throw errnoFailure("could not create $path", failure)
            }
        }
    }

    private fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    private fun errnoFailure(message: String, failure: ErrnoException): RpcException {
        val code = when (failure.errno) {
            OsConstants.EACCES, OsConstants.EPERM -> ErrorCode.PERMISSION_DENIED
            OsConstants.ENOENT -> ErrorCode.NOT_FOUND
            else -> ErrorCode.IO_ERROR
        }
        return RpcException(code, "$message: ${failure.describe()}", failure)
    }

    private companion object {
        /** Readable by every daemon role and the installer; replaced, never edited in place. */
        const val FILE_MODE = 0x1A4
        const val DIRECTORY_MODE = 0x1FF
    }
}
