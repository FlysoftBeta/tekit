package app.tekit.daemon.core.deploy

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.InstalledPackage
import app.tekit.daemon.core.SystemContext
import app.tekit.daemon.core.SystemdLifecycle
import app.tekit.daemon.core.Teardown
import app.tekit.daemon.core.device.DisplayDensity
import app.tekit.daemon.core.device.UserUnlock
import app.tekit.daemon.core.mdm.OemInstaller
import app.tekit.daemon.core.mdm.OwnedApp
import app.tekit.daemon.core.mdm.OwnedAppStore
import app.tekit.daemon.core.rootd.RootdClient
import app.tekit.daemon.core.rootd.RootdLink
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
 * `docs/upgrade.md`. The App streams the four files of the new `current/` into `staging/current`;
 * [commit] validates them, exchanges `staging/current` with `current` in one step, answers the App
 * and hands the instance over to the new release's `teksystemd`. The new release installs its APK,
 * re-asserts tekit's MDM row and relaunches tekrootd; if the App install fails it exchanges
 * `previous` back and hands over to it.
 *
 * Every phase is written to `state/update.json` before the step it names, so whichever release
 * starts next can tell from the phase plus the active `version.json` what has happened. Every
 * switch of releases runs with the instance held exclusively ([SystemdLifecycle]) and ends in an
 * acknowledged handover: a release that does not take the instance lock is switched back.
 */
internal class Updater(
    private val scope: CoroutineScope,
    private val files: StateFiles,
    private val rootd: RootdLink,
    private val system: SystemContext,
    private val installer: OemInstaller,
    private val ownedApps: OwnedAppStore,
    private val display: DisplayDensity,
    private val lifecycle: SystemdLifecycle,
) {
    private val record = StateRecord(Endpoints.UPDATE_STATE_PATH, UpdateRecord.FORMAT, files)
    private val mutex = Mutex()

    /** Transitions hold [mutex]; reads are lock-free. */
    @Volatile
    private var state: UpdaterState = UpdaterState.Loading

    /**
     * Reads the update record once the user has unlocked, then picks the update up where the previous
     * instance left it: a switch in flight is resumed with the instance held exclusively. Until the
     * record is loaded the update RPCs answer UNAVAILABLE.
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
            if (state.statusOrNull()?.phase == UpdatePhase.ROLLED_BACK) watchLateInstall()
        }
    }

    /**
     * A new deployment replaces whatever an earlier self-update left: staging, the parked previous
     * release and the update record. tekboot calls it before it deploys and before [start].
     */
    suspend fun resetForDeployment() = mutex.withLock {
        rootd.withClient { client ->
            removeIfPresent(client, Endpoints.PREVIOUS_DIR)
            removeIfPresent(client, Endpoints.STAGING_DIR)
            client.mkdir(Endpoints.STAGING_DIR, DIRECTORY_MODE)
            client.chmod(Endpoints.STAGING_DIR, DIRECTORY_MODE)
        }
        setStatus(UpdatePhase.IDLE, null, 0, "")
    }

    /** Opens a staging session; an unfinished earlier upload (the App gave up on it) is discarded. */
    suspend fun begin(params: UpdateBeginParams): UpdateStatus = mutex.withLock {
        val loaded = state.loaded()
        if (loaded.status.phase in IN_FLIGHT) {
            throw RpcException(ErrorCode.BAD_REQUEST, "an update is being applied (${loaded.status.phase})")
        }
        if (params.versionCode <= 0 || params.versionName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the update package has no version")
        }
        val current = Release.manifest()
        if (current != null && params.versionCode < current.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "package version ${params.versionCode} is older than the installed ${current.versionCode}",
            )
        }
        if (loaded.upload != null) Log.w(TAG, "discarding an unfinished update upload")
        clearStaging()
        rootd.withClient { it.mkdir(STAGED_CURRENT, DIRECTORY_MODE) }
        setStatus(
            UpdatePhase.PREPARING,
            null,
            params.versionCode,
            params.versionName,
            UploadSession(params.versionCode, params.versionName),
        )
        requireStatus()
    }

    /**
     * Copies one whole file from [input] into `staging/current`, replacing an earlier copy of it in
     * this session. The copy goes to tekrootd in [WRITE_PIECE_BYTES] pieces, each under [mutex] and
     * only while the session that opened the file is still the active one.
     */
    suspend fun write(params: UpdateFileParams, input: InputStream) = lifecycle.lease("receiving a self-update") {
        if (params.name !in ALLOWED_FILES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "unexpected update file ${params.name}")
        }
        if (params.size <= 0 || params.size > UploadLimits.MAX_UPDATE_FILE_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid file size ${params.size}")
        }
        val path = "$STAGED_CURRENT/${params.name}"
        val (session, progress) = mutex.withLock {
            val active = state.loaded().upload
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
            val fresh = UploadProgress(received = 0, total = params.size)
            active.files[params.name] = fresh
            active to fresh
        }
        val buffer = ByteArray(WRITE_PIECE_BYTES)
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
                rootd.withClient { client ->
                    client.fileWrite(
                        path = path,
                        offset = progress.received,
                        truncate = progress.received == 0L,
                        data = if (read == buffer.size) buffer else buffer.copyOf(read),
                    )
                }
                progress.received += read
            }
        }
        if (progress.received != progress.total) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "${params.name} ended after ${progress.received} of ${progress.total} bytes",
            )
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
     * Validates the staged release, switches to it and answers with `restarting`; the handover to
     * the new release follows the reply. A package that fails validation ends the session: staging
     * is cleared and the status records why, so the App can start over.
     */
    suspend fun commit(): UpdateStatus {
        state.loaded()
        val exclusive = lifecycle.exclusive("applying the self-update", SystemdLifecycle.USER_DRAIN_MS)
        try {
            mutex.withLock {
                val active = state.loaded().upload
                    ?: throw RpcException(ErrorCode.BAD_REQUEST, "no update is being uploaded")
                val manifest = try {
                    validateStaged(active)
                } catch (failure: RpcException) {
                    clearStagingQuietly()
                    setStatusAfterFailure(UpdatePhase.FAILED, failure.message, active.versionCode, active.versionName)
                    throw failure
                }
                switchTo(manifest)
            }
        } catch (failure: Throwable) {
            exclusive.release()
            throw failure
        }
        val switched = requireStatus()
        // Only RpcException is an expected failure; any other exception is a bug and propagates,
        // but the finally still gives the instance back.
        scope.launch(Dispatchers.IO) {
            try {
                delay(SystemdLifecycle.REPLY_GRACE_MS)
                val reason = exclusive.handOver(::launchCurrentRelease)
                mutex.withLock { rollBackInPlace(switched, "the new release did not start: $reason") }
            } catch (failure: RpcException) {
                Log.e(TAG, "the handover to ${switched.versionCode} failed: ${failure.describe()}", failure)
            } finally {
                exclusive.release()
            }
        }
        return switched
    }

    /** The status the update RPCs answer with; UNAVAILABLE until the record is loaded. */
    fun requireStatus(): UpdateStatus = state.loaded().status

    /** The status for the daemon's own status report; null until the record is loaded. */
    fun currentStatus(): UpdateStatus? = state.statusOrNull()

    /**
     * Drops an unfinished upload and its staged files. Teardown and the exit hooks call it; an
     * upload never outlives this instance or a removal of tekit. A held [mutex] means a switch owns
     * the update and there is no upload to drop.
     */
    suspend fun abandonUpload() {
        if (!mutex.tryLock()) return
        try {
            val loaded = state as? UpdaterState.Loaded ?: return
            if (loaded.upload == null && loaded.status.phase != UpdatePhase.PREPARING) return
            Log.i(TAG, "abandoning the unfinished update upload")
            try {
                clearStaging()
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

    private suspend fun validateStaged(active: UploadSession): ReleaseManifest {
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
            client.chmod("$STAGED_CURRENT/tekit.apk", FILE_MODE)
            client.chmod("$STAGED_CURRENT/version.json", FILE_MODE)
            client.chmod("$STAGED_CURRENT/tekrootd", EXECUTABLE_MODE)
            client.chmod("$STAGED_CURRENT/teksystemd", EXECUTABLE_MODE)
        }
        val manifest = Release.manifestAt(STAGED_CURRENT)
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "the staged version.json is missing")
        if (manifest.versionCode != active.versionCode || manifest.versionName != active.versionName) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the package manifest says ${manifest.versionCode}/${manifest.versionName}, " +
                    "the upload announced ${active.versionCode}/${active.versionName}",
            )
        }
        val current = Release.manifest()
        if (current != null && manifest.versionCode < current.versionCode) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package is older than the installed version")
        }
        verifyStagedApk(manifest)
        return manifest
    }

    /**
     * Parses the staged APK the way PackageManager will (the parser verifies the v1/v2/v3
     * signatures) and checks it against the manifest: package, version, file MD5 and signer.
     */
    private fun verifyStagedApk(manifest: ReleaseManifest) {
        val apk = File(STAGED_CURRENT, "tekit.apk")
        if (!apk.isFile) throw RpcException(ErrorCode.BAD_REQUEST, "the staged tekit.apk is missing")
        val md5 = try {
            md5Hex(apk)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${apk.path}: ${failure.describe()}", failure)
        }
        if (!md5.equals(manifest.apkMd5, ignoreCase = true)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "staged tekit.apk md5 $md5 does not match ${manifest.apkMd5}")
        }
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        val info = try {
            system.context.packageManager.getPackageArchiveInfo(apk.path, flags)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "could not parse the staged tekit.apk: ${failure.describe()}", failure)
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
        val signature = MessageDigest.getInstance("MD5").digest(signer.toByteArray()).toHex()
        if (!signature.equals(manifest.signature, ignoreCase = true)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "staged tekit.apk signature $signature does not match ${manifest.signature}",
            )
        }
    }

    // ----------------------------------------------------------------------------------------
    // Switch, install, rollback. Every step below runs under [mutex] with the instance exclusive.

    /**
     * Exchanges `staging/current` with `current`, keeps the old release as `previous` and records
     * `restarting`. Whatever fails leaves `current/` holding this process's release and the reason
     * in the status.
     */
    private suspend fun switchTo(manifest: ReleaseManifest) {
        val running = Release.manifest()
            ?: throw RpcException(ErrorCode.INTERNAL, "${Endpoints.CURRENT_DIR}/version.json is missing")
        setStatus(UpdatePhase.SWITCHING, null, manifest.versionCode, manifest.versionName)
        try {
            rootd.withClient { removeIfPresent(it, Endpoints.PREVIOUS_DIR) }
            exchangeIntoCurrent(STAGED_CURRENT, manifest)
        } catch (failure: RpcException) {
            clearStagingQuietly()
            setStatusAfterFailure(
                UpdatePhase.FAILED,
                "could not switch releases: ${failure.describe()}",
                manifest.versionCode,
                manifest.versionName,
            )
            throw failure
        }
        try {
            keepPrevious()
            setStatus(UpdatePhase.RESTARTING, null, manifest.versionCode, manifest.versionName)
        } catch (failure: RpcException) {
            // Without a parked previous release (or a record of the switch) there is no way back
            // after the handover, so this process's release goes back into current/.
            val detail = "could not prepare the handover: ${failure.describe()}"
            val parked = if (Release.manifestAt(Endpoints.PREVIOUS_DIR) == running) Endpoints.PREVIOUS_DIR else STAGED_CURRENT
            try {
                exchangeIntoCurrent(parked, running)
                clearStagingQuietly()
                setStatusAfterFailure(UpdatePhase.FAILED, detail, manifest.versionCode, manifest.versionName)
            } catch (back: RpcException) {
                setStatusAfterFailure(
                    UpdatePhase.FAILED,
                    "$detail; could not switch back: ${back.describe()}",
                    manifest.versionCode,
                    manifest.versionName,
                )
            }
            throw failure
        }
    }

    /** What the next release finds in `update.json`, decided against the active `version.json`. */
    private suspend fun resume(persisted: UpdateStatus, exclusive: SystemdLifecycle.Exclusive) {
        val active = Release.manifest()?.versionCode
        when (persisted.phase) {
            UpdatePhase.PREPARING -> {
                clearStaging()
                setStatus(UpdatePhase.IDLE, null, 0, "")
            }
            UpdatePhase.SWITCHING, UpdatePhase.RESTARTING, UpdatePhase.INSTALLING_APP ->
                if (active == persisted.versionCode) {
                    keepPrevious()
                    installCurrentApp(persisted, exclusive)
                } else {
                    clearStaging()
                    setStatus(
                        UpdatePhase.FAILED,
                        "the switch to ${persisted.versionCode} did not happen",
                        persisted.versionCode,
                        persisted.versionName,
                    )
                }
            UpdatePhase.ROLLING_BACK ->
                if (active == persisted.versionCode) {
                    rollBackAndHandOver(persisted, persisted.detail ?: "rollback interrupted", exclusive)
                } else {
                    setStatus(UpdatePhase.ROLLED_BACK, persisted.detail, persisted.versionCode, persisted.versionName)
                }
            UpdatePhase.IDLE, UpdatePhase.COMPLETE, UpdatePhase.FAILED, UpdatePhase.ROLLED_BACK -> Unit
        }
    }

    /**
     * Installs the release's APK unless a newer App is already installed. A same-version update
     * reinstalls too. If that reinstall fails, the App still runs the target version, so the update
     * completes with the failure in its detail instead of rolling back.
     */
    private suspend fun installCurrentApp(target: UpdateStatus, exclusive: SystemdLifecycle.Exclusive) {
        setStatus(UpdatePhase.INSTALLING_APP, null, target.versionCode, target.versionName)
        val before = installedPackage()
        var installProblem: String? = null
        if (before == null || before.versionCode <= target.versionCode) {
            try {
                display.measure()
            } catch (failure: RpcException) {
                Log.w(TAG, "could not measure the display density: ${failure.describe()}", failure)
            }
            try {
                installer.install(listOf(Endpoints.CURRENT_APK), Endpoints.APP_PACKAGE, target.versionCode, INSTALL_TIMEOUT)
            } catch (failure: RpcException) {
                val message = failure.describe()
                if (installedVersionCode() < target.versionCode) {
                    rollBackAndHandOver(target, message, exclusive)
                    return
                }
                if (before?.versionCode == target.versionCode) {
                    installProblem = "App not reinstalled: $message"
                }
            }
        }
        val detail = listOfNotNull(installProblem, finishRelease())
            .takeIf { it.isNotEmpty() }
            ?.joinToString("; ")
        setStatus(UpdatePhase.COMPLETE, detail, target.versionCode, target.versionName)
        try {
            system.startApp()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not start the App after the update: ${failure.describe()}")
        }
    }

    /**
     * The App runs the new release: re-assert tekit's MDM row in both databases for the new APK,
     * then replace the tekrootd that survived the switch with the new binary. Neither step can be
     * rolled back any more, so a failure is reported in the COMPLETE status detail instead of
     * failing the update.
     */
    private suspend fun finishRelease(): String? {
        val problems = mutableListOf<String>()
        try {
            ownedApps.assert(OwnedApp.Self)
            system.sendRefreshDataBroadcast()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not refresh tekit's MDM row: ${failure.describe()}", failure)
            problems += "MDM row not refreshed: ${failure.describe()}"
        }
        try {
            rootd.restart()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not relaunch tekrootd: ${failure.describe()}", failure)
            problems += "tekrootd not relaunched: ${failure.describe()}"
        }
        return problems.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /**
     * This process runs the release the switch left behind and the new one did not start: exchange
     * `previous` (this process's release) back into `current`. The failed release stays in
     * `previous`.
     */
    private suspend fun rollBackInPlace(target: UpdateStatus, detail: String) {
        Log.e(TAG, "rolling ${target.versionCode} back: $detail")
        val restored = Release.manifestAt(Endpoints.PREVIOUS_DIR)
        if (restored == null) {
            setStatusAfterFailure(UpdatePhase.FAILED, "$detail; there is no previous release", target.versionCode, target.versionName)
            return
        }
        try {
            setStatus(UpdatePhase.ROLLING_BACK, detail, target.versionCode, target.versionName)
            exchangeIntoCurrent(Endpoints.PREVIOUS_DIR, restored)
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

    /**
     * The App install of [target] failed: exchange `previous` (the release before [target]) back into
     * `current` and hand over to it. The failed release stays in `previous` so a late App install
     * can still switch forward to it. If the restored release does not start, this release goes
     * back into `current/` and keeps running.
     */
    private suspend fun rollBackAndHandOver(target: UpdateStatus, detail: String, exclusive: SystemdLifecycle.Exclusive) {
        Log.e(TAG, "rolling ${target.versionCode} back: $detail")
        val restored = Release.manifestAt(Endpoints.PREVIOUS_DIR)
        if (restored == null) {
            setStatus(UpdatePhase.FAILED, "$detail; there is no previous release", target.versionCode, target.versionName)
            return
        }
        setStatus(UpdatePhase.ROLLING_BACK, detail, target.versionCode, target.versionName)
        try {
            exchangeIntoCurrent(Endpoints.PREVIOUS_DIR, restored)
        } catch (failure: RpcException) {
            setStatusAfterFailure(
                UpdatePhase.FAILED,
                "$detail; rollback failed: ${failure.describe()}",
                target.versionCode,
                target.versionName,
            )
            return
        }
        setStatus(UpdatePhase.ROLLED_BACK, detail, target.versionCode, target.versionName)
        val reason = exclusive.handOver(::launchCurrentRelease)
        switchBackAfterFailedStart(target, "$detail; the restored release did not start: $reason")
    }

    /**
     * The release this process handed over to did not start. This process's release sits in
     * `previous`; it goes back into `current/`, and the update ends as failed.
     */
    private suspend fun switchBackAfterFailedStart(target: UpdateStatus, detail: String) {
        val own = Release.manifestAt(Endpoints.PREVIOUS_DIR)
        try {
            if (own != null) exchangeIntoCurrent(Endpoints.PREVIOUS_DIR, own)
            setStatusAfterFailure(UpdatePhase.FAILED, detail, target.versionCode, target.versionName)
        } catch (failure: RpcException) {
            setStatusAfterFailure(
                UpdatePhase.FAILED,
                "$detail; could not switch back: ${failure.describe()}",
                target.versionCode,
                target.versionName,
            )
        }
    }

    /**
     * An OEM install that timed out may still complete. While the rolled-back release is active
     * and the App reports the failed release's version, switch forward to it again.
     */
    private suspend fun watchLateInstall() {
        while (true) {
            val rolledBack = state.statusOrNull() ?: return
            if (rolledBack.phase != UpdatePhase.ROLLED_BACK) return
            if (System.currentTimeMillis() - rolledBack.updatedAt > LATE_INSTALL_WINDOW_MS) return
            // After a same-version rollback the installed App already reports the target version,
            // which says nothing about a late install.
            val active = Release.manifest()?.versionCode ?: return
            if (active >= rolledBack.versionCode) return
            if (installedVersionCode() >= rolledBack.versionCode) {
                val exclusive = try {
                    lifecycle.exclusive("switching to the late-installed release", SystemdLifecycle.USER_DRAIN_MS)
                } catch (failure: RpcException) {
                    Log.i(TAG, "postponing the switch forward: ${failure.describe()}")
                    delay(LATE_INSTALL_POLL_MS)
                    continue
                }
                try {
                    mutex.withLock { switchForward(rolledBack, exclusive) }
                } catch (failure: RpcException) {
                    Log.e(TAG, "could not switch forward after a late install: ${failure.describe()}", failure)
                } finally {
                    exclusive.release()
                }
                return
            }
            delay(LATE_INSTALL_POLL_MS)
        }
    }

    private suspend fun switchForward(target: UpdateStatus, exclusive: SystemdLifecycle.Exclusive) {
        if (state.statusOrNull() != target) return
        val parked = Release.manifestAt(Endpoints.PREVIOUS_DIR)
        if (parked == null || parked.versionCode != target.versionCode) return
        Log.i(TAG, "the App reached ${target.versionCode} after the rollback; switching forward")
        setStatus(UpdatePhase.SWITCHING, null, target.versionCode, target.versionName)
        exchangeIntoCurrent(Endpoints.PREVIOUS_DIR, parked)
        setStatus(UpdatePhase.RESTARTING, null, target.versionCode, target.versionName)
        val reason = exclusive.handOver(::launchCurrentRelease)
        switchBackAfterFailedStart(target, "the switch forward to ${target.versionCode} did not start: $reason")
    }

    /**
     * Exchanges [source] with `current/` so that `current/` holds [incoming]. A failure whose code
     * says the exchange may have run is not taken at its word: once tekrootd is reachable again it
     * has finished every earlier request, so `current/version.json` then tells whether the swap
     * happened. Releases with identical manifests are interchangeable, so equality is enough.
     * Throws only when `current/` does not hold [incoming].
     */
    private suspend fun exchangeIntoCurrent(source: String, incoming: ReleaseManifest) {
        try {
            rootd.withClient { it.exchange(source, Endpoints.CURRENT_DIR) }
        } catch (failure: RpcException) {
            if (!failure.code.mayHaveExecuted) throw failure
            try {
                rootd.client()
            } catch (unreachable: RpcException) {
                // A tekrootd that cannot be reached runs nothing; the file system is final.
                Log.w(TAG, "tekrootd is unreachable after the exchange: ${unreachable.message}")
            }
            if (Release.manifest() != incoming) throw failure
            Log.w(TAG, "the exchange reported ${failure.code}, but current/ holds the incoming release")
        }
    }

    private fun launchCurrentRelease() = Release.launch(DAEMON_ARGUMENT)

    /** After the exchange the old release sits at `staging/current`; it becomes `previous`. */
    private suspend fun keepPrevious() {
        if (File(Endpoints.PREVIOUS_DIR).exists() || Release.manifestAt(STAGED_CURRENT) == null) return
        rootd.withClient { it.rename(STAGED_CURRENT, Endpoints.PREVIOUS_DIR) }
    }

    private suspend fun clearStagingQuietly() {
        try {
            clearStaging()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not clear ${Endpoints.STAGING_DIR}: ${failure.describe()}")
        }
    }

    /** Leaves an empty `staging/`; the directory is written through tekfiled. */
    private suspend fun clearStaging() {
        rootd.withClient { client ->
            removeIfPresent(client, Endpoints.STAGING_DIR)
            client.mkdir(Endpoints.STAGING_DIR, DIRECTORY_MODE)
            client.chmod(Endpoints.STAGING_DIR, DIRECTORY_MODE)
        }
    }

    private suspend fun removeIfPresent(client: RootdClient, path: String) {
        try {
            client.remove(path, recursive = true)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
        }
    }

    private fun installedVersionCode(): Int = installedPackage()?.versionCode ?: -1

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
        const val STAGED_CURRENT = "${Endpoints.STAGING_DIR}/current"
        const val DAEMON_ARGUMENT = "daemon"
        val INSTALL_TIMEOUT = 10.minutes
        const val LATE_INSTALL_WINDOW_MS = 10 * 60_000L
        const val LATE_INSTALL_POLL_MS = 5_000L
        const val DIRECTORY_MODE = 0x1FF
        const val FILE_MODE = 0x1A4
        const val EXECUTABLE_MODE = 0x1ED

        /** Raw bytes per tekrootd write; a request frame is at most 1 MiB. */
        const val WRITE_PIECE_BYTES = 512 * 1024
        val ALLOWED_FILES = setOf("tekit.apk", "tekrootd", "teksystemd", "version.json")
        const val RESUME_WAIT_MS = 60_000L
        val RESUMED = setOf(
            UpdatePhase.PREPARING,
            UpdatePhase.SWITCHING,
            UpdatePhase.RESTARTING,
            UpdatePhase.INSTALLING_APP,
            UpdatePhase.ROLLING_BACK,
        )
        val IN_FLIGHT = setOf(
            UpdatePhase.SWITCHING,
            UpdatePhase.RESTARTING,
            UpdatePhase.INSTALLING_APP,
            UpdatePhase.ROLLING_BACK,
        )
    }
}
