package app.tekit.daemon.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe

/** The installed `app.tekit` facts of one user read back around an installation update. */
internal data class InstalledUpdateApp(
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val sourceDir: String,
)

/**
 * The side effects of one `update.install`, bound by the handler to the daemon's main-user and
 * managed-user services.
 *
 * The request stream is consumed only by the main install when the main Companion is installed, or
 * by the managed install when the main Companion is absent. The managed install otherwise reads the
 * file descriptor opened from the main Companion's installed source directory.
 */
internal interface UpdateInstallSteps {
    fun upsertMainRow(row: MdmRow)

    fun refreshMainMdm()

    fun installMainFromStream()

    fun readMainInstalled(): InstalledUpdateApp

    fun restoreMainRow(): Boolean

    fun installManagedFromMain(mainSourceDir: String)

    /** Installs the managed App directly from the request APK stream. */
    fun installManagedFromStream()

    fun readManagedInstalled(): InstalledUpdateApp

    /** Whether the managed App session attached when the update started is still attached. */
    fun managedSessionStillAttached(): Boolean

    fun scheduleRestartFrom(sourceDir: String)

    fun recordError(message: String)
}

/**
 * The package, version and signer checks of an installation update.
 *
 * The daemon does not parse APK bytes: the install verifies the streamed bytes against the request
 * md5 and size and confirms the installed version. The signer is checked against each installed
 * placement before anything is written and against the installed main Companion and managed App
 * afterwards, so a request that does not describe the installed build is refused.
 */
internal object UpdateChecks {
    fun requireReplacement(request: UpdateRequest, installed: InstalledUpdateApp) {
        if (!request.signature.equals(installed.signature, ignoreCase = true)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "update signature ${request.signature} does not match the installed " +
                    "${installed.signature}",
            )
        }
        if (request.versionCode < installed.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "update version ${request.versionCode} is lower than the installed " +
                    "${installed.versionCode}",
            )
        }
    }

    fun requireInstalled(
        request: UpdateRequest,
        installed: InstalledUpdateApp,
        label: String,
    ) {
        if (!request.signature.equals(installed.signature, ignoreCase = true)) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "$label is signed with ${installed.signature}, expected ${request.signature}",
            )
        }
        if (installed.versionCode < request.versionCode) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "$label reports version ${installed.versionCode}, below the target " +
                    "${request.versionCode}",
            )
        }
        if (installed.sourceDir.isBlank()) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "$label reports no source directory",
            )
        }
    }

    /** Whether [installed] is the target build and can be restarted from its source directory. */
    fun matches(request: UpdateRequest, installed: InstalledUpdateApp): Boolean =
        installed.versionCode >= request.versionCode &&
            installed.signature.equals(request.signature, ignoreCase = true) &&
            installed.sourceDir.isNotBlank()
}

/**
 * Runs one installation update. It updates the managed App always and updates the main Companion
 * only when it was installed when the update started:
 *
 * - main Companion installed: writes the target main-user self row, installs the main Companion
 *   from the request stream through the framework install primitive (which ensures the install
 *   whitelist), reads the installed version back and rewrites the row, sends the explicit MDM
 *   refresh, then installs the managed App from the main Companion's installed APK through the
 *   same primitive;
 * - main Companion absent: installs the managed App directly from the request stream through the
 *   framework install primitive (which ensures the install whitelist) and sends the explicit MDM
 *   refresh, without writing the main-user row and without creating or recovering the main
 *   Companion.
 *
 * The target version must be at least both installed placements' versions (the managed App alone
 * when the main Companion is absent), so a retry after a partial update cannot downgrade the
 * placement that already reached a higher version. The request signature must match each installed
 * placement.
 *
 * A failure before the managed install starts (the main-installed branch only) restores the main
 * row when the main Companion session attached at call start is still attached; otherwise the
 * target row stays and the reason is recorded. A failure after the main Companion is installed
 * keeps the actual main row, records the managed readback and the attached managed App session
 * state, and restarts from the managed installed path when the readback proves the target build is
 * installed. A failure in the main-absent branch records the managed readback and session state
 * and schedules the same restart; it never reads, restores or otherwise recovers a main placement.
 *
 * The returned [UpdateStatus] reports the confirmed target version of the managed install. The App
 * settles a reply lost while the managed App process is replaced from the managed installed
 * version.
 */
internal class UpdateFlow(
    private val request: UpdateRequest,
    private val targetRow: MdmRow?,
    private val managedInstalledAtStart: InstalledUpdateApp,
    private val mainInstalledAtStart: InstalledUpdateApp?,
    private val mainSessionAttachedAtStart: Boolean,
    private val steps: UpdateInstallSteps,
) {
    fun run(): UpdateStatus {
        UpdateChecks.requireReplacement(request, managedInstalledAtStart)
        mainInstalledAtStart?.let { UpdateChecks.requireReplacement(request, it) }
        return if (mainInstalledAtStart == null) {
            installManagedOnly()
        } else {
            updateMainAndManaged()
        }
    }

    private fun installManagedOnly(): UpdateStatus = try {
        steps.installManagedFromStream()
        steps.refreshMainMdm()
        val managed = steps.readManagedInstalled()
        UpdateChecks.requireInstalled(request, managed, "the managed App")
        steps.scheduleRestartFrom(managed.sourceDir)
        UpdateStatus(
            phase = UpdatePhase.INSTALLED,
            targetVersionCode = request.versionCode,
        )
    } catch (failure: Exception) {
        recoverManagedFailure(failure, main = null)
        throw failure
    }

    private fun updateMainAndManaged(): UpdateStatus {
        val row = targetRow
            ?: throw RpcException(
                ErrorCode.INTERNAL,
                "update.install has an installed main Companion but no target row",
            )
        var rowWritten = false
        try {
            steps.upsertMainRow(row)
            rowWritten = true
            steps.installMainFromStream()
        } catch (failure: Exception) {
            if (rowWritten) {
                rollbackMainRow(failure)
            }
            throw failure
        }
        val main = try {
            val installed = steps.readMainInstalled()
            UpdateChecks.requireInstalled(request, installed, "the main Companion")
            steps.upsertMainRow(
                UpdateRow.rewrite(row, installed.versionCode, installed.versionName),
            )
            installed
        } catch (failure: Exception) {
            steps.recordError(
                "update.install installed the main Companion but could not confirm or record " +
                    "it: ${failure.describe()}",
            )
            throw failure
        }
        steps.refreshMainMdm()
        return try {
            steps.installManagedFromMain(main.sourceDir)
            val managed = steps.readManagedInstalled()
            UpdateChecks.requireInstalled(request, managed, "the managed App")
            steps.scheduleRestartFrom(managed.sourceDir)
            UpdateStatus(
                phase = UpdatePhase.INSTALLED,
                targetVersionCode = request.versionCode,
            )
        } catch (failure: Exception) {
            recoverManagedFailure(failure, main)
            throw failure
        }
    }

    private fun rollbackMainRow(failure: Exception) {
        if (steps.restoreMainRow()) {
            return
        }
        val reason = if (mainSessionAttachedAtStart) {
            "the main Companion session changed or ended"
        } else {
            "no main Companion was attached"
        }
        steps.recordError(
            "update.install failed after the target main Companion row was written; $reason, " +
                "so the target row stays: ${failure.describe()}",
        )
    }

    private fun recoverManagedFailure(failure: Exception, main: InstalledUpdateApp?) {
        val attached = try {
            steps.managedSessionStillAttached()
        } catch (_: Exception) {
            false
        }
        val managed = try {
            steps.readManagedInstalled()
        } catch (_: Exception) {
            null
        }
        if (managed != null && UpdateChecks.matches(request, managed)) {
            steps.recordError(
                "update.install failed after the managed App reached target " +
                    "${request.versionCode}; restarting from its installed path: " +
                    failure.describe(),
            )
            try {
                steps.scheduleRestartFrom(managed.sourceDir)
            } catch (scheduleFailure: Exception) {
                steps.recordError(
                    "update.install could not schedule the managed App restart: " +
                        scheduleFailure.describe(),
                )
            }
            return
        }
        val managedState = "managed App installed version ${managed?.versionCode ?: "unknown"}, " +
            "managed App session " + (if (attached) "still attached" else "gone or changed")
        if (main == null) {
            steps.recordError(
                "update.install failed with no main Companion installed; $managedState: " +
                    failure.describe(),
            )
            return
        }
        steps.recordError(
            "update.install failed after the main Companion was installed as " +
                "${main.versionCode}; main row target ${request.versionCode}, $managedState: " +
                failure.describe(),
        )
    }
}
