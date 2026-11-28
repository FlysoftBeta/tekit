package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException

/**
 * Writes to the deployment directory. teksystemd reaches the directory through tekfiled because
 * uid 1000 may not write it; tekadbd runs as shell and writes it directly. Every write goes through
 * a temporary file and an atomic rename so a crash never leaves a torn state file.
 */
internal interface StateFiles {
    suspend fun write(path: String, bytes: ByteArray)

    suspend fun remove(path: String, recursive: Boolean)

    suspend fun rename(from: String, to: String)

    suspend fun ensureDirectory(path: String, mode: Int)
}

/** State files written through tekrootd's file helper, the only writable path for uid 1000. */
internal class RootdStateFiles(private val rootd: RootdLink) : StateFiles {
    override suspend fun write(path: String, bytes: ByteArray) {
        val temporary = "$path.tmp"
        rootd.withClient { client ->
            client.fileWrite(temporary, offset = 0, truncate = true, data = bytes)
            client.rename(temporary, path)
        }
    }

    override suspend fun remove(path: String, recursive: Boolean) {
        rootd.withClient { client ->
            try {
                client.remove(path, recursive)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
        }
    }

    override suspend fun rename(from: String, to: String) {
        rootd.withClient { it.rename(from, to) }
    }

    override suspend fun ensureDirectory(path: String, mode: Int) {
        if (File(path).isDirectory) return
        rootd.withClient { client ->
            try {
                client.mkdir(path, mode)
            } catch (failure: RpcException) {
                // Another writer may have created it between the check and the mkdir.
                if (failure.code != ErrorCode.IO_ERROR || !File(path).isDirectory) throw failure
            }
        }
    }
}

/** Direct state writes for tekadbd, which runs as shell and can write the 0777 state directory. */
internal class DirectStateFiles : StateFiles {
    override suspend fun write(path: String, bytes: ByteArray) {
        val temporary = File("$path.tmp")
        try {
            temporary.writeBytes(bytes)
            if (!temporary.renameTo(File(path))) {
                throw IOException("could not rename ${temporary.path} to $path")
            }
        } catch (failure: IOException) {
            temporary.delete()
            throw RpcException(ErrorCode.IO_ERROR, "could not write $path: ${failure.message}", failure)
        }
    }

    override suspend fun remove(path: String, recursive: Boolean) {
        val file = File(path)
        val removed = if (recursive) file.deleteRecursively() else file.delete() || !file.exists()
        if (!removed) {
            throw RpcException(ErrorCode.IO_ERROR, "could not remove $path")
        }
    }

    override suspend fun rename(from: String, to: String) {
        if (!File(from).renameTo(File(to))) {
            throw RpcException(ErrorCode.IO_ERROR, "could not rename $from to $to")
        }
    }

    override suspend fun ensureDirectory(path: String, mode: Int) {
        val directory = File(path)
        if (directory.isDirectory) return
        if (!directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, "could not create $path")
        }
    }
}

/**
 * teksystemd's state writer. The installer makes `state/` world-writable, so a direct atomic
 * write/rename usually succeeds even for uid 1000 and works before tekrootd is online; when the
 * directory layout is older (not writable) it falls back to tekfiled through tekrootd.
 */
internal class PreferredStateFiles(private val rootd: RootdLink) : StateFiles {
    private val direct = DirectStateFiles()
    private val viaRootd by lazy { RootdStateFiles(rootd) }

    override suspend fun write(path: String, bytes: ByteArray) =
        directOrRootd("write $path", { direct.write(path, bytes) }) { viaRootd.write(path, bytes) }

    override suspend fun remove(path: String, recursive: Boolean) =
        directOrRootd("remove $path", { direct.remove(path, recursive) }) { viaRootd.remove(path, recursive) }

    override suspend fun rename(from: String, to: String) =
        directOrRootd("rename $from", { direct.rename(from, to) }) { viaRootd.rename(from, to) }

    override suspend fun ensureDirectory(path: String, mode: Int) {
        if (File(path).isDirectory) return
        // A directory that does not exist yet should be created with the documented mode.
        viaRootd.ensureDirectory(path, mode)
    }

    private suspend fun directOrRootd(
        operation: String,
        directBlock: suspend () -> Unit,
        rootdBlock: suspend () -> Unit,
    ) {
        try {
            directBlock()
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.IO_ERROR && failure.code != ErrorCode.PERMISSION_DENIED) throw failure
            Log.w(TAG, "direct $operation failed, using tekrootd: ${failure.message}")
            rootdBlock()
        }
    }

    private companion object {
        const val TAG = "teksystemd-state"
    }
}
