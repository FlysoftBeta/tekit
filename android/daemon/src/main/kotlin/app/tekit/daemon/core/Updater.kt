package app.tekit.daemon.core

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.InstalledPackage
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateBeginParams
import app.tekit.protocol.UpdateFileParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateRecord
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.UploadLimits
import app.tekit.protocol.describe
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Teksystemd-side self update; the state machine and its crash windows are specified in
 * `docs/upgrade.md`. The App streams `tekit.apk` and `version.json` into [Endpoints.SDCARD_INCOMING_DIR];
 * [commit] validates them, stashes the installed APK at [Endpoints.SDCARD_ROLLBACK_APK], answers the
 * App, installs the new APK in place (the versionCode never changes) and hands the instance over to
 * the new build. A build that does not take the instance lock is rolled back by reinstalling the
 * stash. Once the new build holds the instance the update is forward-only.
 *
 * Every phase is written to `state/update.json` before the step it names, so whichever build starts
 * next can tell from the phase plus its own manifest (`versionName` identifies a build) what has
 * happened. The install and the handover run with the instance held exclusively ([SystemdLifecycle]).
 */
internal class Updater(
    private val scope: CoroutineScope,
    private val files: StateFiles,
    private val system: SystemContext,
    private val installer: OemInstaller,
    private val ownedApps: OwnedAppStore,
    private val display: DisplayDensity,
    private val lifecycle: SystemdLifecycle,
) {
    private val record = StateRecord(Endpoints.SDCARD_UPDATE_STATE_PATH, UpdateRecord.FORMAT, files)
    private val mutex = Mutex()

    /** Transitions hold [mutex]; reads are lock-free. */
    @Volatile
    private var state: UpdaterState = UpdaterState.Loading

    /**
     * Reads the update record once the user has unlocked, then picks the update up where the previous
     * instance left it: an unfinished install, handover or rollback is resumed with the instance held
     * exclusively. Until the record is loaded the update RPCs answer UNAVAILABLE.
     */
    fun start() {
        scope.launch(Dispatchers.IO) {
            UserUnlock.awaitIndefinitely(system)
            val persisted = try {
                record.read()?.status ?: idle()
            } catch (failure: RpcException) {
                Log.e(TAG, "could not read the update state: ${failure.describe()}", failure)
                state = UpdaterState.Unreadable(failure)
                return@launch
            }
            val exclusive = if (persisted.phase in RESUMED) {
                try {
                    lifecycle.exclusiveWhenFree("resuming the self-update", RESUME_WAIT_MS)
                } catch (failure: RpcException) {
                    Log.e(TAG, "could not resume the pending update: ${failure.describe()}", failure)
                    mutex.withLock { state = UpdaterState.Loaded(persisted) }
                    return@launch
                }
            } else {
                null
            }
            try {
                mutex.withLock {
                    state = UpdaterState.Loaded(persisted)
                    if (exclusive != null) resume(persisted, exclusive)
                }
            } catch (failure: RpcException) {
                Log.e(TAG, "could not resume the pending update: ${failure.describe()}", failure)
            } finally {
                exclusive?.release()
            }
        }
    }

    /**
     * A new deployment replaces whatever an earlier self-update left: the uploaded package, the
     * rollback stash and the update record. tekboot calls it before it deploys and before [start].
     */
    suspend fun resetForDeployment() = mutex.withLock {
        clearIncoming()
        files.remove(Endpoints.SDCARD_ROLLBACK_APK)
        setStatus(UpdatePhase.IDLE, null, 0, "")
    }

    /** Opens an upload session; an unfinished earlier upload (the App gave up on it) is discarded. */
    suspend fun begin(params: UpdateBeginParams): UpdateStatus {
        // An install can hold the mutex for minutes; the phase answers without waiting for it.
        if (state.statusOrNull()?.phase in IN_FLIGHT) {
            throw RpcException(ErrorCode.BAD_REQUEST, "an update is being applied (${state.statusOrNull()?.phase})")
        }
        return mutex.withLock {
            val loaded = state.loaded()
            if (loaded.status.phase in IN_FLIGHT) {
                throw RpcException(ErrorCode.BAD_REQUEST, "an update is being applied (${loaded.status.phase})")
            }
            if (params.versionCode <= 0 || params.versionName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "the update package has no version")
            }
            if (loaded.upload != null) Log.w(TAG, "discarding an unfinished update upload")
            clearIncoming()
            setStatus(
                UpdatePhase.PREPARING,
                null,
                params.versionCode,
                params.versionName,
                UploadSession(params.versionCode, params.versionName),
            )
            requireStatus()
        }
    }

    /**
     * Copies one whole file from [input] into the incoming directory, replacing an earlier copy of
     * it in this session. Each piece is written under [mutex] and only while the session that opened
     * the file is still the active one.
     */
    suspend fun write(params: UpdateFileParams, input: InputStream) = lifecycle.lease("receiving a self-update") {
        if (params.name !in ALLOWED_FILES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "unexpected update file ${params.name}")
        }
        if (params.size <= 0 || params.size > UploadLimits.MAX_UPDATE_FILE_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid file size ${params.size}")
        }
        val path = "${Endpoints.SDCARD_INCOMING_DIR}/${params.name}"
        val (session, progress) = mutex.withLock {
            val active = state.loaded().upload
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
            val fresh = UploadProgress(received = 0, total = params.size)
            active.files[params.name] = fresh
            active to fresh
        }
        val buffer = ByteArray(WRITE_PIECE_BYTES)
        withContext(Dispatchers.IO) { openForWrite(path) }.use { output ->
            while (true) {
                val read = withContext(Dispatchers.IO) { readPiece(input, buffer, params.name) }
                if (read == 0) break
                if (progress.received + read > progress.total) {
                    throw RpcException(ErrorCode.BAD_REQUEST, "${params.name} exceeds its declared size")
                }
                mutex.withLock {
                    if (state.loaded().upload !== session || session.files[params.name] !== progress) {
                        throw RpcException(ErrorCode.BAD_REQUEST, "the upload of ${params.name} was replaced")
                    }
                    withContext(Dispatchers.IO) { writePiece(output, buffer, read, path) }
                    progress.received += read
                }
            }
            withContext(Dispatchers.IO) { syncFile(output, path) }
        }
        if (progress.received != progress.total) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "${params.name} ended after ${progress.received} of ${progress.total} bytes",
            )
        }
    }

    private fun openForWrite(path: String): FileOutputStream = try {
        FileOutputStream(path)
    } catch (failure: IOException) {
        throw RpcException(ErrorCode.IO_ERROR, "could not open $path: ${failure.describe()}", failure)
    }

    private fun writePiece(output: FileOutputStream, buffer: ByteArray, length: Int, path: String) {
        try {
            output.write(buffer, 0, length)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not write $path: ${failure.describe()}", failure)
        }
    }

    private fun syncFile(output: FileOutputStream, path: String) {
        try {
            output.fd.sync()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not sync $path: ${failure.describe()}", failure)
        }
    }

    /** Fills [buffer] as far as the stream allows; 0 only at the end of the stream. */
    private fun readPiece(input: InputStream, buffer: ByteArray, name: String): Int {
        var filled = 0
        try {
            while (filled < buffer.size) {
                val read = input.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                filled += read
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read $name: ${failure.describe()}", failure)
        }
        return filled
    }

    /**
     * Validates the uploaded package, stashes the installed APK and answers with `installing_app`;
     * the install and the handover to the new build follow the reply. A package that fails
     * validation ends the session: the upload is cleared and the status records why, so the App can
     * start over.
     */
    suspend fun commit(): UpdateStatus {
        state.loaded()
        val exclusive = lifecycle.exclusive("applying the self-update", SystemdLifecycle.USER_DRAIN_MS)
        try {
            mutex.withLock {
                val active = state.loaded().upload
                    ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
                try {
                    val manifest = validateUploaded(active)
                    stashInstalledApk()
                    setStatus(UpdatePhase.INSTALLING_APP, null, manifest.versionCode, manifest.versionName)
                } catch (failure: RpcException) {
                    clearIncomingQuietly()
                    setStatusAfterFailure(UpdatePhase.FAILED, failure.message, active.versionCode, active.versionName)
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            exclusive.release()
            throw failure
        }
        val installing = requireStatus()
        // Only RpcException is an expected failure; any other exception is a bug and propagates,
        // but the finally still gives the instance back.
        scope.launch(Dispatchers.IO) {
            try {
                delay(SystemdLifecycle.REPLY_GRACE_MS)
                mutex.withLock { installAndHandOver(installing, exclusive) }
            } catch (failure: RpcException) {
                Log.e(TAG, "the update to ${installing.versionName} failed: ${failure.describe()}", failure)
            } finally {
                exclusive.release()
            }
        }
        return installing
    }

    /** The status the update RPCs answer with; UNAVAILABLE until the record is loaded. */
    fun requireStatus(): UpdateStatus = state.loaded().status

    /** The status for the daemon's own status report; null until the record is loaded. */
    fun currentStatus(): UpdateStatus? = state.statusOrNull()

    /**
     * Drops an unfinished upload and its files. Teardown and the exit hooks call it; an upload never
     * outlives this instance or a removal of tekit. A held [mutex] means an install owns the update
     * and there is no upload to drop.
     */
    suspend fun abandonUpload() {
        if (!mutex.tryLock()) return
        try {
            val loaded = state as? UpdaterState.Loaded ?: return
            if (loaded.upload == null && loaded.status.phase != UpdatePhase.PREPARING) return
            Log.i(TAG, "abandoning the unfinished update upload")
            try {
                clearIncoming()
                setStatus(UpdatePhase.IDLE, null, 0, "")
            } catch (failure: RpcException) {
                Log.w(TAG, "could not clear the abandoned upload: ${failure.describe()}")
                state = UpdaterState.Loaded(idle())
            }
        } finally {
            mutex.unlock()
        }
    }

    // ----------------------------------------------------------------------------------------
    // Validation.

    private fun validateUploaded(active: UploadSession): ReleaseManifest {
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
        val manifest = Release.manifestAt(Endpoints.SDCARD_INCOMING_DIR)
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "the uploaded version.json is missing")
        if (manifest.versionCode != active.versionCode || manifest.versionName != active.versionName) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the package manifest says ${manifest.versionCode}/${manifest.versionName}, " +
                    "the upload announced ${active.versionCode}/${active.versionName}",
            )
        }
        // A build is told apart by its versionName (the versionCode never changes), so the running
        // build's name cannot be the target.
        if (manifest.versionName == Release.manifest()?.versionName) {
            throw RpcException(ErrorCode.BAD_REQUEST, "${manifest.versionName} is the running build")
        }
        verifyUploadedApk(manifest)
        return manifest
    }

    /**
     * Parses the uploaded APK the way PackageManager will (the parser verifies the v1/v2/v3
     * signatures) and checks it against the manifest: package, version, file MD5 and signer.
     */
    private fun verifyUploadedApk(manifest: ReleaseManifest) {
        val apk = File(Endpoints.SDCARD_INCOMING_DIR, APK_NAME)
        if (!apk.isFile) throw RpcException(ErrorCode.BAD_REQUEST, "the uploaded tekit.apk is missing")
        val md5 = try {
            md5Hex(apk)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${apk.path}: ${failure.describe()}", failure)
        }
        if (!md5.equals(manifest.apkMd5, ignoreCase = true)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "uploaded tekit.apk md5 $md5 does not match ${manifest.apkMd5}")
        }
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        val info = try {
            system.context.packageManager.getPackageArchiveInfo(apk.path, flags)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "could not parse the uploaded tekit.apk: ${failure.describe()}", failure)
        } ?: throw RpcException(ErrorCode.BAD_REQUEST, "the uploaded tekit.apk is not a valid signed package")
        if (info.packageName != Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the uploaded APK is ${info.packageName}, not ${Endpoints.APP_PACKAGE}",
            )
        }
        if (info.longVersionCode != manifest.versionCode.toLong()) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the uploaded APK is version ${info.longVersionCode}, the manifest says ${manifest.versionCode}",
            )
        }
        @Suppress("DEPRECATION")
        val signers = info.signingInfo?.apkContentsSigners ?: info.signatures
        val signer = signers?.singleOrNull()
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "the uploaded tekit.apk must have exactly one signer")
        val signature = MessageDigest.getInstance("MD5").digest(signer.toByteArray()).toHex()
        if (!signature.equals(manifest.signature, ignoreCase = true)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "uploaded tekit.apk signature $signature does not match ${manifest.signature}",
            )
        }
    }

    // ----------------------------------------------------------------------------------------
    // Install, handover, rollback. Every step below runs under [mutex] with the instance exclusive.

    /** Copies the APK PackageManager runs now to the rollback stash, replacing the previous stash. */
    private fun stashInstalledApk() {
        val installed = installedPackage()
            ?: throw RpcException(ErrorCode.NOT_FOUND, "${Endpoints.APP_PACKAGE} is not installed; there is no APK to stash")
        files.copyFile(installed.apkPath, Endpoints.SDCARD_ROLLBACK_APK)
    }

    /** What the next instance does with the record, decided against the manifest of the build it runs. */
    private suspend fun resume(persisted: UpdateStatus, exclusive: SystemdLifecycle.Exclusive) {
        val runsTarget = Release.manifest()?.versionName == persisted.versionName
        when (persisted.phase) {
            UpdatePhase.PREPARING -> {
                clearIncoming()
                setStatus(UpdatePhase.IDLE, null, 0, "")
            }
            UpdatePhase.INSTALLING_APP -> when {
                runsTarget -> finish(persisted)
                installedPackage()?.versionName == persisted.versionName -> handOver(persisted, exclusive)
                else -> {
                    clearIncoming()
                    setStatus(
                        UpdatePhase.FAILED,
                        "the install of ${persisted.versionName} did not complete",
                        persisted.versionCode,
                        persisted.versionName,
                    )
                }
            }
            // The new build never took over (this process still runs the old one) or it did and is
            // finishing; the build that runs decides.
            UpdatePhase.RESTARTING ->
                if (runsTarget) finish(persisted) else rollBack(persisted, "the new build did not take over the instance")
            UpdatePhase.ROLLING_BACK -> rollBack(persisted, persisted.detail ?: "rollback interrupted")
            UpdatePhase.IDLE, UpdatePhase.COMPLETE, UpdatePhase.FAILED, UpdatePhase.ROLLED_BACK -> Unit
        }
    }

    /**
     * Installs the uploaded APK over the running one and hands the instance to it. A failed install
     * leaves the old APK in place unless PackageManager says otherwise, so only an install that left
     * neither build behind is rolled back.
     */
    private suspend fun installAndHandOver(target: UpdateStatus, exclusive: SystemdLifecycle.Exclusive) {
        try {
            display.measure()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not measure the display density: ${failure.describe()}", failure)
        }
        try {
            installer.install(
                listOf("${Endpoints.SDCARD_INCOMING_DIR}/$APK_NAME"),
                Endpoints.APP_PACKAGE,
                target.versionCode,
                INSTALL_TIMEOUT,
            )
        } catch (failure: RpcException) {
            val problem = failure.describe()
            val installed = installedPackage()?.versionName
            when (installed) {
                target.versionName -> Log.w(TAG, "the install reported a failure but ${target.versionName} is installed: $problem")
                Release.manifest()?.versionName -> {
                    clearIncomingQuietly()
                    setStatus(UpdatePhase.FAILED, problem, target.versionCode, target.versionName)
                    return
                }
                else -> {
                    rollBack(target, problem)
                    return
                }
            }
        }
        clearIncomingQuietly()
        handOver(target, exclusive)
    }

    /**
     * Records `restarting` and gives the instance to the new build. Until it holds the lock the
     * update can still be rolled back; a build that does not take it ends in [rollBack].
     */
    private suspend fun handOver(target: UpdateStatus, exclusive: SystemdLifecycle.Exclusive) {
        setStatus(UpdatePhase.RESTARTING, null, target.versionCode, target.versionName)
        val reason = exclusive.handOver { Release.launch(DAEMON_ARGUMENT) }
        rollBack(target, "the new build did not start: $reason")
    }

    /**
     * The new build holds the instance: re-assert tekit's MDM row for it and end the update.
     * Nothing can be rolled back any more, so a failed refresh is reported in the COMPLETE detail.
     */
    private suspend fun finish(target: UpdateStatus) {
        var detail: String? = null
        try {
            ownedApps.assert(OwnedApp.Self)
            system.sendRefreshDataBroadcast()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not refresh tekit's MDM row: ${failure.describe()}", failure)
            detail = "MDM row not refreshed: ${failure.describe()}"
        }
        setStatus(UpdatePhase.COMPLETE, detail, target.versionCode, target.versionName)
        try {
            files.remove(Endpoints.SDCARD_ROLLBACK_APK)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not remove the rollback stash: ${failure.describe()}")
        }
        try {
            system.startApp()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not start the App after the update: ${failure.describe()}")
        }
    }

    /** Reinstalls the stashed APK; only valid while the new build has not taken the instance. */
    private suspend fun rollBack(target: UpdateStatus, detail: String) {
        Log.e(TAG, "rolling ${target.versionName} back: $detail")
        if (!File(Endpoints.SDCARD_ROLLBACK_APK).isFile) {
            setStatusAfterFailure(
                UpdatePhase.FAILED,
                "$detail; there is no rollback stash",
                target.versionCode,
                target.versionName,
            )
            return
        }
        try {
            setStatus(UpdatePhase.ROLLING_BACK, detail, target.versionCode, target.versionName)
            installer.install(listOf(Endpoints.SDCARD_ROLLBACK_APK), Endpoints.APP_PACKAGE, target.versionCode, INSTALL_TIMEOUT)
            setStatus(UpdatePhase.ROLLED_BACK, detail, target.versionCode, target.versionName)
        } catch (failure: RpcException) {
            setStatusAfterFailure(
                UpdatePhase.FAILED,
                "$detail; rollback failed: ${failure.describe()}",
                target.versionCode,
                target.versionName,
            )
        }
    }

    private fun clearIncomingQuietly() {
        try {
            clearIncoming()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not clear ${Endpoints.SDCARD_INCOMING_DIR}: ${failure.describe()}")
        }
    }

    /** Leaves an empty incoming directory. */
    private fun clearIncoming() {
        files.ensureDirectory(Endpoints.SDCARD_INCOMING_DIR)
        for (name in ALLOWED_FILES) files.remove("${Endpoints.SDCARD_INCOMING_DIR}/$name")
    }

    private fun installedPackage(): InstalledPackage? = try {
        Framework.installedPackage(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        // NOT_FOUND: the App is not installed.
        null
    }

    private fun md5Hex(file: File): String {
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

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** Persists the phase before the caller acts on it; a status that cannot be written stops the update. */
    private fun setStatus(
        phase: UpdatePhase,
        detail: String?,
        versionCode: Int,
        versionName: String,
        upload: UploadSession? = null,
    ) {
        val next = UpdateStatus(phase, detail, versionCode, versionName, System.currentTimeMillis())
        record.write(UpdateRecord(status = next))
        state = UpdaterState.Loaded(next, upload)
    }

    /**
     * Records the end of a failed step. The App learns the outcome even when the record cannot be
     * written; the next start then decides from the phase on disk and the active release.
     */
    private fun setStatusAfterFailure(phase: UpdatePhase, detail: String?, versionCode: Int, versionName: String) {
        try {
            setStatus(phase, detail, versionCode, versionName)
        } catch (failure: RpcException) {
            Log.e(TAG, "could not record $phase: ${failure.describe()}", failure)
            state = UpdaterState.Loaded(UpdateStatus(phase, detail, versionCode, versionName, System.currentTimeMillis()))
        }
    }

    private fun idle(): UpdateStatus = UpdateStatus(UpdatePhase.IDLE, null, 0, "", System.currentTimeMillis())

    private companion object {
        const val TAG = "teksystemd-update"
        const val DAEMON_ARGUMENT = "daemon"
        const val APK_NAME = "tekit.apk"
        val INSTALL_TIMEOUT = 10.minutes

        /** Raw bytes per write piece, so a replaced session is noticed between pieces. */
        const val WRITE_PIECE_BYTES = 512 * 1024
        val ALLOWED_FILES = listOf(APK_NAME, "version.json")
        const val RESUME_WAIT_MS = 60_000L
        val RESUMED = setOf(
            UpdatePhase.PREPARING,
            UpdatePhase.INSTALLING_APP,
            UpdatePhase.RESTARTING,
            UpdatePhase.ROLLING_BACK,
        )
        val IN_FLIGHT = setOf(
            UpdatePhase.INSTALLING_APP,
            UpdatePhase.RESTARTING,
            UpdatePhase.ROLLING_BACK,
        )
    }
}
