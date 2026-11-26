package app.tekit.daemon.systemd

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateBeginParams
import app.tekit.protocol.UpdateFileChunk
import app.tekit.protocol.UpdateFileResult
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.WireJson
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.jar.JarFile
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Teksystemd-side self update. The App unpacks the `tar.zst` package and streams the four files of
 * `current/` here; this class validates them, swaps the version directories atomically, restarts
 * the daemons and finally installs the matching APK through the OEM SDK service.
 */
internal class Updater(
    private val scope: CoroutineScope,
    private val store: BootstrapStore,
    private val rootd: RootdLink,
    private val sdk: MdmSdkClient,
) {
    private data class Progress(var received: Long, var total: Long)

    private class Session(val versionCode: Int, val versionName: String) {
        val files = mutableMapOf<String, Progress>()
    }

    private val mutex = Mutex()
    private var session: Session? = null
    private val mutableStatus = MutableStateFlow(readStatus())
    val status: StateFlow<UpdateStatus> = mutableStatus.asStateFlow()

    fun start() {
        scope.launch(Dispatchers.IO) { resumeOnStartup() }
    }

    suspend fun begin(params: UpdateBeginParams): UpdateStatus = withContextMutex {
        if (session != null) throw RpcException(ErrorCode.BAD_REQUEST, "an update is already being uploaded")
        val current = store.currentManifest()
        if (current != null && params.versionCode <= current.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "package version ${params.versionCode} is not newer than the installed ${current.versionCode}",
            )
        }
        if (params.versionCode <= 0 || params.versionName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package manifest has no version")
        }
        rootd.withClient { client ->
            try {
                client.remove(Endpoints.STAGING_DIR, recursive = true)
            } catch (failure: RpcException) {
                // A missing staging directory is the normal case.
            }
            client.mkdir("${Endpoints.STAGING_DIR}/current", 0x1FF)
        }
        session = Session(params.versionCode, params.versionName)
        setStatus(UpdatePhase.PREPARING, null, params.versionCode, params.versionName)
        mutableStatus.value
    }

    suspend fun write(chunk: UpdateFileChunk): UpdateFileResult = withContextMutex {
        val active = session ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
        if (chunk.name !in ALLOWED_FILES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "unexpected update file ${chunk.name}")
        }
        val data = try {
            Base64.getDecoder().decode(chunk.base64)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid base64 chunk for ${chunk.name}", failure)
        }
        if (data.isEmpty() || data.size > MAX_CHUNK_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "chunk of ${data.size} bytes is outside 1..$MAX_CHUNK_BYTES")
        }
        if (chunk.totalSize <= 0 || chunk.totalSize > MAX_FILE_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid file size ${chunk.totalSize}")
        }
        val progress = active.files[chunk.name]
        if (progress == null) {
            if (chunk.offset != 0L) throw RpcException(ErrorCode.BAD_REQUEST, "${chunk.name} must start at offset 0")
            active.files[chunk.name] = Progress(0, chunk.totalSize)
        } else if (progress.total != chunk.totalSize) {
            throw RpcException(ErrorCode.BAD_REQUEST, "${chunk.name} changed size during the upload")
        }
        val currentProgress = active.files.getValue(chunk.name)
        if (chunk.offset != currentProgress.received) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "${chunk.name} chunk starts at ${chunk.offset}, expected ${currentProgress.received}",
            )
        }
        if (currentProgress.received + data.size > currentProgress.total) {
            throw RpcException(ErrorCode.BAD_REQUEST, "${chunk.name} exceeds its declared size")
        }
        rootd.withClient { client ->
            client.fileWrite(
                path = "${Endpoints.STAGING_DIR}/current/${chunk.name}",
                offset = chunk.offset,
                truncate = chunk.offset == 0L,
                data = data,
            )
        }
        currentProgress.received += data.size
        return@withContextMutex UpdateFileResult(currentProgress.received)
    }

    suspend fun commit(): UpdateStatus = withContextMutex {
        val active = session ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
        for (name in ALLOWED_FILES) {
            val progress = active.files[name]
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "update file $name is missing")
            if (progress.received != progress.total) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "$name is ${progress.received}/${progress.total} bytes; upload is incomplete",
                )
            }
        }
        val manifest = readStagedManifest()
        if (manifest.versionCode != active.versionCode || manifest.versionName != active.versionName) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "package manifest says ${manifest.versionCode}/${manifest.versionName}, " +
                    "upload announced ${active.versionCode}/${active.versionName}",
            )
        }
        val current = store.currentManifest()
        if (current != null && manifest.versionCode <= current.versionCode) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package is not newer than the installed version")
        }
        verifyStagedApk(manifest)
        rootd.withClient { client ->
            client.chmod("${Endpoints.STAGING_DIR}/current/tekit.apk", 0x1A4)
            client.chmod("${Endpoints.STAGING_DIR}/current/version.json", 0x1A4)
            client.chmod("${Endpoints.STAGING_DIR}/current/tekrootd", 0x1ED)
            client.chmod("${Endpoints.STAGING_DIR}/current/teksystemd", 0x1ED)
        }
        switchToStaged(manifest)
        // switchToStaged never returns: the daemon exits and tekrootd respawns it.
        throw RpcException(ErrorCode.INTERNAL, "unreachable")
    }

    fun currentStatus(): UpdateStatus = mutableStatus.value

    private suspend fun resumeOnStartup() {
        val persisted = readStatus()
        when (persisted.phase) {
            UpdatePhase.SWITCHING, UpdatePhase.RESTARTING, UpdatePhase.INSTALLING_APP -> {
                val current = store.currentManifest()
                if (current == null || current.versionCode != persisted.versionCode) {
                    setStatus(UpdatePhase.FAILED, "installed release does not match the update being applied", 0, "")
                    return
                }
                installStagedApp(persisted)
            }
            UpdatePhase.PREPARING -> {
                rootd.withClient { client ->
                    try {
                        client.remove(Endpoints.STAGING_DIR, recursive = true)
                    } catch (failure: RpcException) {
                        // Nothing to clean up.
                    }
                }
                setStatus(UpdatePhase.IDLE, null, 0, "")
            }
            else -> Unit
        }
    }

    private suspend fun switchToStaged(manifest: ReleaseManifest) {
        setStatus(UpdatePhase.SWITCHING, null, manifest.versionCode, manifest.versionName)
        rootd.withClient { client ->
            try {
                client.remove(Endpoints.PREVIOUS_DIR, recursive = true)
            } catch (failure: RpcException) {
                // No previous release yet.
            }
            client.rename(Endpoints.CURRENT_DIR, Endpoints.PREVIOUS_DIR)
            client.rename("${Endpoints.STAGING_DIR}/current", Endpoints.CURRENT_DIR)
        }
        setStatus(UpdatePhase.RESTARTING, null, manifest.versionCode, manifest.versionName)
        rootd.withClient { it.respawnSystemd(RESPAWN_DELAY_MS) }
        delay(500)
        Log.i(TAG, "switched to ${manifest.versionCode}/${manifest.versionName}; restarting teksystemd")
        exitProcess(0)
    }

    private suspend fun installStagedApp(persisted: UpdateStatus) {
        setStatus(UpdatePhase.INSTALLING_APP, null, persisted.versionCode, persisted.versionName)
        try {
            sdk.silentInstall(Endpoints.CURRENT_APK)
            val deadline = System.currentTimeMillis() + INSTALL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val installed = try {
                    Framework.versionCode(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
                } catch (failure: RpcException) {
                    -1
                }
                if (installed >= persisted.versionCode) {
                    setStatus(UpdatePhase.COMPLETE, null, persisted.versionCode, persisted.versionName)
                    rootd.withClient {
                        it.startApp("${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.MainActivity")
                    }
                    return
                }
                delay(INSTALL_POLL_MS)
            }
            rollback("the App was not updated within ${INSTALL_TIMEOUT_MS / 1000}s")
        } catch (failure: RpcException) {
            rollback(failure.message ?: "App installation failed")
        }
    }

    private suspend fun rollback(detail: String) {
        Log.e(TAG, "rolling the update back: $detail")
        rootd.withClient { client ->
            try {
                client.remove("${Endpoints.STAGING_DIR}/failed", recursive = true)
            } catch (failure: RpcException) {
                // Nothing to remove.
            }
            try {
                client.rename(Endpoints.CURRENT_DIR, "${Endpoints.STAGING_DIR}/failed")
                client.rename(Endpoints.PREVIOUS_DIR, Endpoints.CURRENT_DIR)
                setStatus(UpdatePhase.ROLLED_BACK, detail, 0, "")
                client.respawnSystemd(RESPAWN_DELAY_MS)
            } catch (failure: RpcException) {
                setStatus(UpdatePhase.FAILED, "$detail; rollback failed: ${failure.message}", 0, "")
            }
        }
        delay(500)
        exitProcess(0)
    }

    private fun readStagedManifest(): ReleaseManifest {
        val file = File(Endpoints.STAGING_DIR, "current/version.json")
        if (!file.isFile) throw RpcException(ErrorCode.BAD_REQUEST, "staged version.json is missing")
        return try {
            WireJson.json.decodeFromString(ReleaseManifest.serializer(), file.readText())
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid staged version.json: ${failure.message}", failure)
        }
    }

    private fun verifyStagedApk(manifest: ReleaseManifest) {
        val apk = File(Endpoints.STAGING_DIR, "current/tekit.apk")
        if (!apk.isFile) throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk is missing")
        val md5 = digestHex("MD5", apk)
        if (!md5.equals(manifest.apkMd5, ignoreCase = true)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk md5 $md5 does not match ${manifest.apkMd5}")
        }
        val signature = try {
            JarFile(apk).use { jar ->
                val entry = jar.entries().asSequence().firstOrNull { candidate ->
                    candidate.name.startsWith("META-INF/") &&
                        (candidate.name.endsWith(".RSA") || candidate.name.endsWith(".DSA") || candidate.name.endsWith(".EC"))
                } ?: throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk is not signed")
                val certificate = jar.getInputStream(entry).use { input ->
                    CertificateFactory.getInstance("X.509").generateCertificates(input)
                        .firstOrNull() as? X509Certificate
                        ?: throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk has no signing certificate")
                }
                digestHex("MD5", certificate.encoded)
            }
        } catch (failure: RpcException) {
            throw failure
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.BAD_REQUEST, "could not read the staged tekit.apk signature", failure)
        }
        if (!signature.equals(manifest.signature, ignoreCase = true)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk signature $signature does not match ${manifest.signature}")
        }
    }

    private fun digestHex(algorithm: String, file: File): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun digestHex(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }

    private fun readStatus(): UpdateStatus {
        val file = File(Endpoints.STATE_DIR, "update.json")
        if (!file.isFile) return idle()
        return try {
            WireJson.json.decodeFromString(UpdateStatus.serializer(), file.readText())
        } catch (failure: Exception) {
            idle()
        }
    }

    private suspend fun setStatus(phase: UpdatePhase, detail: String?, versionCode: Int, versionName: String) {
        val status = UpdateStatus(
            phase = phase,
            detail = detail,
            versionCode = versionCode,
            versionName = versionName,
            updatedAt = System.currentTimeMillis(),
        )
        mutableStatus.value = status
        try {
            store.writeFile(
                "${Endpoints.STATE_DIR}/update.json",
                WireJson.json.encodeToString(UpdateStatus.serializer(), status) + "\n",
            )
        } catch (failure: RpcException) {
            Log.e(TAG, "could not persist the update status", failure)
        }
    }

    private fun idle(): UpdateStatus =
        UpdateStatus(UpdatePhase.IDLE, null, 0, "", System.currentTimeMillis())

    private suspend fun <T> withContextMutex(block: suspend () -> T): T = mutex.withLock { block() }

    private companion object {
        const val TAG = "teksystemd-update"
        const val MAX_CHUNK_BYTES = 512 * 1024
        const val MAX_FILE_BYTES = 256L * 1024 * 1024
        const val RESPAWN_DELAY_MS = 1_500
        const val INSTALL_TIMEOUT_MS = 180_000L
        const val INSTALL_POLL_MS = 1_000L
        val ALLOWED_FILES = setOf("tekit.apk", "tekrootd", "teksystemd", "version.json")
    }
}
