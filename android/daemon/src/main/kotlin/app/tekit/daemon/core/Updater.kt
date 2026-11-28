package app.tekit.daemon.core

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateBeginParams
import app.tekit.protocol.UpdateFileChunk
import app.tekit.protocol.UpdateFileResult
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateRecord
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.UploadLimits
import app.tekit.protocol.WireJson
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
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
import kotlinx.serialization.json.JsonObject

/**
 * Teksystemd-side self update. The App unpacks the `tar.zst` package and streams the four files of
 * `current/` here; this class validates them, swaps the version directories, restarts teksystemd,
 * installs the matching APK through the OEM broadcast, re-asserts tekit's MDM row and finally
 * relaunches tekrootd from the new release.
 *
 * Every phase is persisted before the step it describes, so a restart in the middle of the switch
 * continues or rolls back from `state/update.json`.
 */
internal class Updater(
    private val scope: CoroutineScope,
    private val files: StateFiles,
    private val rootd: RootdLink,
    private val system: SystemContext,
    private val sdk: MdmSdkClient,
    private val mdm: MdmOperations,
) {
    private data class Progress(var received: Long, val total: Long)

    private class Session(val versionCode: Int, val versionName: String) {
        val files = mutableMapOf<String, Progress>()
    }

    private val mutex = Mutex()
    private var session: Session? = null
    private val mutableStatus = MutableStateFlow(idle())
    val status: StateFlow<UpdateStatus> = mutableStatus.asStateFlow()

    fun start() {
        scope.launch(Dispatchers.IO) {
            loadPersistedStatus()
            try {
                migrateLegacy()
            } catch (failure: RpcException) {
                Log.e(TAG, "could not migrate ${Endpoints.UPDATE_STATE_PATH}: ${failure.message}", failure)
            }
            loadPersistedStatus()
            try {
                resume()
            } catch (failure: RpcException) {
                Log.e(TAG, "could not resume the pending update: ${failure.message}", failure)
            }
        }
    }

    /** Opens a staging session; an unfinished earlier upload (the App gave up on it) is discarded. */
    suspend fun begin(params: UpdateBeginParams): UpdateStatus = mutex.withLock {
        if (session != null) Log.w(TAG, "discarding an unfinished update upload")
        session = null
        if (params.versionCode <= 0 || params.versionName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the update package has no version")
        }
        val current = Release.manifest()
        if (current != null && params.versionCode <= current.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "package version ${params.versionCode} is not newer than the installed ${current.versionCode}",
            )
        }
        clearStaging()
        rootd.withClient { it.mkdir("${Endpoints.STAGING_DIR}/current", DIRECTORY_MODE) }
        session = Session(params.versionCode, params.versionName)
        setStatus(UpdatePhase.PREPARING, null, params.versionCode, params.versionName)
        mutableStatus.value
    }

    suspend fun write(chunk: UpdateFileChunk): UpdateFileResult = mutex.withLock {
        val active = session ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
        if (chunk.name !in ALLOWED_FILES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "unexpected update file ${chunk.name}")
        }
        val data = try {
            Base64.getDecoder().decode(chunk.base64)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid base64 chunk for ${chunk.name}", failure)
        }
        if (data.isEmpty() || data.size > UploadLimits.MAX_CHUNK_BYTES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "chunk of ${data.size} bytes is outside 1..${UploadLimits.MAX_CHUNK_BYTES}",
            )
        }
        if (chunk.totalSize <= 0 || chunk.totalSize > UploadLimits.MAX_UPDATE_FILE_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid file size ${chunk.totalSize}")
        }
        var progress = active.files[chunk.name]
        if (progress == null) {
            if (chunk.offset != 0L) {
                throw RpcException(ErrorCode.BAD_REQUEST, "${chunk.name} must start at offset 0")
            }
            progress = Progress(received = 0, total = chunk.totalSize)
            active.files[chunk.name] = progress
        } else if (progress.total != chunk.totalSize) {
            throw RpcException(ErrorCode.BAD_REQUEST, "${chunk.name} changed size during the upload")
        }
        if (chunk.offset != progress.received) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "${chunk.name} chunk starts at ${chunk.offset}, expected ${progress.received}",
            )
        }
        if (progress.received + data.size > progress.total) {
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
        progress.received += data.size
        UpdateFileResult(progress.received)
    }

    /**
     * Validates the staged release and switches to it. A package that fails validation ends the
     * session: staging is cleared and the status records why, so the App can start over.
     */
    suspend fun commit(): UpdateStatus = mutex.withLock {
        val active = session ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
        session = null
        val manifest = try {
            validateStaged(active)
        } catch (failure: RpcException) {
            clearStaging()
            setStatus(UpdatePhase.FAILED, failure.message, active.versionCode, active.versionName)
            throw failure
        }
        switchToStaged(manifest)
    }

    fun currentStatus(): UpdateStatus = mutableStatus.value

    private suspend fun validateStaged(active: Session): ReleaseManifest {
        for (name in ALLOWED_FILES) {
            val progress = active.files[name]
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "update file $name is missing")
            if (progress.received != progress.total) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "$name is ${progress.received}/${progress.total} bytes; the upload is incomplete",
                )
            }
        }
        rootd.withClient { client ->
            client.chmod("${Endpoints.STAGING_DIR}/current/tekit.apk", FILE_MODE)
            client.chmod("${Endpoints.STAGING_DIR}/current/version.json", FILE_MODE)
            client.chmod("${Endpoints.STAGING_DIR}/current/tekrootd", EXECUTABLE_MODE)
            client.chmod("${Endpoints.STAGING_DIR}/current/teksystemd", EXECUTABLE_MODE)
        }
        val manifest = readStagedManifest()
        if (manifest.versionCode != active.versionCode || manifest.versionName != active.versionName) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the package manifest says ${manifest.versionCode}/${manifest.versionName}, " +
                    "the upload announced ${active.versionCode}/${active.versionName}",
            )
        }
        val current = Release.manifest()
        if (current != null && manifest.versionCode <= current.versionCode) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package is not newer than the installed version")
        }
        verifyStagedApk(manifest)
        return manifest
    }

    /** Leaves an empty `staging/`; the directory is written through tekfiled. */
    private suspend fun clearStaging() {
        rootd.withClient { client ->
            try {
                client.remove(Endpoints.STAGING_DIR, recursive = true)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
            client.mkdir(Endpoints.STAGING_DIR, DIRECTORY_MODE)
            client.chmod(Endpoints.STAGING_DIR, DIRECTORY_MODE)
        }
    }

    private suspend fun resume() {
        val persisted = mutableStatus.value
        when (persisted.phase) {
            UpdatePhase.SWITCHING, UpdatePhase.RESTARTING, UpdatePhase.INSTALLING_APP -> resumeSwitch(persisted)
            UpdatePhase.PREPARING -> {
                clearStaging()
                setStatus(UpdatePhase.IDLE, null, 0, "")
            }
            else -> Unit
        }
    }

    private suspend fun resumeSwitch(persisted: UpdateStatus) {
        val current = Release.manifest()
        if (current == null || current.versionCode != persisted.versionCode) {
            setStatus(
                UpdatePhase.FAILED,
                "the active release does not match the update being applied",
                persisted.versionCode,
                persisted.versionName,
            )
            return
        }
        installCurrentApp(persisted)
    }

    private suspend fun installCurrentApp(persisted: UpdateStatus) {
        setStatus(UpdatePhase.INSTALLING_APP, null, persisted.versionCode, persisted.versionName)
        try {
            sdk.silentInstall(Endpoints.CURRENT_APK)
            awaitVersionCode(persisted.versionCode)
        } catch (failure: RpcException) {
            if (installedVersionCode() < persisted.versionCode) {
                rollback(failure.message ?: "the App installation failed")
                return
            }
        }
        sdk.removePublishedApk()
        val detail = finishRelease()
        setStatus(UpdatePhase.COMPLETE, detail, persisted.versionCode, persisted.versionName)
        system.startApp()
    }

    /**
     * The App runs the new release: re-assert tekit's MDM row for the new APK, then replace the
     * tekrootd that survived the switch with the new binary. Neither step can be rolled back any
     * more, so a failure is reported in the COMPLETE status detail instead of failing the update.
     */
    private suspend fun finishRelease(): String? {
        val problems = mutableListOf<String>()
        try {
            mdm.syncBoth(SyncPlan(ensureRow = SelfRecord.row(Release.manifestOrThrow())))
            system.sendRefreshDataBroadcast()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not refresh tekit's MDM row: ${failure.message}", failure)
            problems += "MDM row not refreshed: ${failure.message}"
        }
        try {
            rootd.restart()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not relaunch tekrootd: ${failure.message}", failure)
            problems += "tekrootd not relaunched: ${failure.message}"
        }
        return problems.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    private suspend fun awaitVersionCode(versionCode: Int) {
        val deadline = System.currentTimeMillis() + INSTALL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (installedVersionCode() >= versionCode) return
            delay(INSTALL_POLL_MS)
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "the App was not updated to $versionCode within ${INSTALL_TIMEOUT_MS / 1000}s",
        )
    }

    private fun installedVersionCode(): Int = try {
        Framework.versionCode(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        -1
    }

    private suspend fun rollback(detail: String) {
        Log.e(TAG, "rolling the update back: $detail")
        try {
            rootd.withClient { client ->
                try {
                    client.remove("${Endpoints.STAGING_DIR}/failed", recursive = true)
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.NOT_FOUND) throw failure
                }
                client.rename(Endpoints.CURRENT_DIR, "${Endpoints.STAGING_DIR}/failed")
                client.rename(Endpoints.PREVIOUS_DIR, Endpoints.CURRENT_DIR)
            }
        } catch (failure: RpcException) {
            setStatus(UpdatePhase.FAILED, "$detail; rollback failed: ${failure.message}", 0, "")
            return
        }
        setStatus(UpdatePhase.ROLLED_BACK, detail, 0, "")
        spawnDaemon()
        delay(RESTART_DELAY_MS)
        exitProcess(0)
    }

    /**
     * Swaps `staging/current` in as `current`. When the second rename fails the first one is
     * undone before the failure is reported, so `current/` always holds a complete release.
     */
    private suspend fun switchToStaged(manifest: ReleaseManifest): Nothing {
        setStatus(UpdatePhase.SWITCHING, null, manifest.versionCode, manifest.versionName)
        try {
            rootd.withClient { client ->
                try {
                    client.remove(Endpoints.PREVIOUS_DIR, recursive = true)
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.NOT_FOUND) throw failure
                }
                client.rename(Endpoints.CURRENT_DIR, Endpoints.PREVIOUS_DIR)
                try {
                    client.rename("${Endpoints.STAGING_DIR}/current", Endpoints.CURRENT_DIR)
                } catch (failure: RpcException) {
                    client.rename(Endpoints.PREVIOUS_DIR, Endpoints.CURRENT_DIR)
                    throw failure
                }
            }
        } catch (failure: RpcException) {
            setStatus(UpdatePhase.FAILED, "could not switch releases: ${failure.message}", 0, "")
            throw failure
        }
        setStatus(UpdatePhase.RESTARTING, null, manifest.versionCode, manifest.versionName)
        spawnDaemon()
        delay(RESTART_DELAY_MS)
        Log.i(TAG, "switched to ${manifest.versionCode}/${manifest.versionName}; restarting teksystemd")
        exitProcess(0)
    }

    private fun spawnDaemon() {
        val command = listOf(
            Endpoints.APP_PROCESS,
            "-Djava.class.path=${Endpoints.CURRENT_APK}",
            "/system/bin",
            "--nice-name=${Role.SYSTEMD.processName}",
            Endpoints.TEKDAEMON_MAIN,
        )
        try {
            ProcessBuilder(command)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                .start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not start the new teksystemd: ${failure.message}", failure)
        }
    }

    private fun readStagedManifest(): ReleaseManifest {
        val file = File(Endpoints.STAGING_DIR, "current/version.json")
        if (!file.isFile) throw RpcException(ErrorCode.BAD_REQUEST, "the staged version.json is missing")
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.message}", failure)
        }
        return StateRecords.decodeManifest(text)
    }

    /**
     * Parses the staged APK the way PackageManager will (the parser verifies the v1/v2/v3
     * signatures) and checks it against the manifest: package, version, file MD5 and signer.
     */
    private fun verifyStagedApk(manifest: ReleaseManifest) {
        val apk = File(Endpoints.STAGING_DIR, "current/tekit.apk")
        if (!apk.isFile) throw RpcException(ErrorCode.BAD_REQUEST, "the staged tekit.apk is missing")
        val md5 = try {
            digestHex(apk)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${apk.path}: ${failure.message}", failure)
        }
        if (!md5.equals(manifest.apkMd5, ignoreCase = true)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk md5 $md5 does not match ${manifest.apkMd5}")
        }
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        val info = try {
            system.context.packageManager.getPackageArchiveInfo(apk.path, flags)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "could not parse the staged tekit.apk: ${failure.message}", failure)
        } ?: throw RpcException(ErrorCode.BAD_REQUEST, "the staged tekit.apk is not a valid signed package")
        if (info.packageName != Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the staged APK is ${info.packageName}, not ${Endpoints.APP_PACKAGE}",
            )
        }
        if (info.longVersionCode != manifest.versionCode.toLong()) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the staged APK is version ${info.longVersionCode}, the manifest says ${manifest.versionCode}",
            )
        }
        @Suppress("DEPRECATION")
        val signers = info.signingInfo?.apkContentsSigners ?: info.signatures
        val signer = signers?.singleOrNull()
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "the staged tekit.apk must have exactly one signer")
        val signature = md5Hex(signer.toByteArray())
        if (!signature.equals(manifest.signature, ignoreCase = true)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "staged tekit.apk signature $signature does not match ${manifest.signature}",
            )
        }
    }

    private fun digestHex(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun md5Hex(bytes: ByteArray): String = MessageDigest.getInstance("MD5").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun loadPersistedStatus() {
        val file = File(Endpoints.UPDATE_STATE_PATH)
        if (!file.isFile) {
            mutableStatus.value = idle()
            return
        }
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            Log.e(TAG, "could not read ${file.path}: ${failure.message}", failure)
            mutableStatus.value = idle()
            return
        }
        val record = try {
            StateRecords.decodeUpdate(text)
        } catch (failure: RpcException) {
            mutableStatus.value = idle()
            return
        }
        mutableStatus.value = record.status
    }

    /**
     * Translates the 0.15 bare `UpdateStatus` into the current record, backing up the original
     * first. A file that is neither format is backed up and reset: a switch that already happened
     * cannot be inferred from it, and keeping the raw text is the only way back.
     */
    private suspend fun migrateLegacy() {
        val file = File(Endpoints.UPDATE_STATE_PATH)
        if (!file.isFile) return
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.message}", failure)
        }
        try {
            StateRecords.decodeUpdate(text)
            return
        } catch (failure: RpcException) {
            // Not the current record; fall through to the legacy shape.
            Log.d(TAG, "update.json is not the current record: ${failure.message}")
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        val isEnvelope = try {
            (WireJson.json.parseToJsonElement(text) as? JsonObject)?.containsKey("version") == true
        } catch (failure: IllegalArgumentException) {
            false
        }
        if (isEnvelope) {
            backup(DIRECTORY_CORRUPT_PREFIX + System.currentTimeMillis(), bytes)
            writeRecord(UpdateRecord(status = idle()))
            return
        }
        val legacy = try {
            StateRecords.wrapLegacyUpdate(text)
        } catch (failure: RpcException) {
            backup(DIRECTORY_CORRUPT_PREFIX + System.currentTimeMillis(), bytes)
            writeRecord(UpdateRecord(status = idle()))
            return
        }
        backup(DIRECTORY_LEGACY, bytes)
        writeRecord(legacy)
    }

    private suspend fun backup(directory: String, bytes: ByteArray) {
        val target = "${Endpoints.STATE_BACKUP_DIR}/$directory"
        files.ensureDirectory(Endpoints.STATE_BACKUP_DIR)
        files.ensureDirectory(target)
        files.write("$target/update.json", bytes)
    }

    private suspend fun writeRecord(record: UpdateRecord) {
        files.write(
            Endpoints.UPDATE_STATE_PATH,
            StateRecords.encodeUpdate(record).toByteArray(Charsets.UTF_8),
        )
        mutableStatus.value = record.status
    }

    /** Persists the phase before the caller acts on it; a status that cannot be written stops the update. */
    private suspend fun setStatus(phase: UpdatePhase, detail: String?, versionCode: Int, versionName: String) {
        val status = UpdateStatus(
            phase = phase,
            detail = detail,
            versionCode = versionCode,
            versionName = versionName,
            updatedAt = System.currentTimeMillis(),
        )
        writeRecord(UpdateRecord(status = status))
    }

    private fun idle(): UpdateStatus = UpdateStatus(UpdatePhase.IDLE, null, 0, "", System.currentTimeMillis())

    private companion object {
        const val TAG = "teksystemd-update"
        const val INSTALL_TIMEOUT_MS = 180_000L
        const val INSTALL_POLL_MS = 1_000L
        const val RESTART_DELAY_MS = 500L
        const val DIRECTORY_MODE = 0x1FF
        const val FILE_MODE = 0x1A4
        const val EXECUTABLE_MODE = 0x1ED
        const val DIRECTORY_LEGACY = "legacy-0.15"
        const val DIRECTORY_CORRUPT_PREFIX = "corrupt-"
        val ALLOWED_FILES = setOf("tekit.apk", "tekrootd", "teksystemd", "version.json")
    }
}
