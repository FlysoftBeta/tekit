package app.tekit.daemon.teardown

import android.os.UserManager
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.CompanionProfile
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.mdm.MdmPolicyCleanup
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SystemAssociationRestore
import app.tekit.daemon.system.VpnRestore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.describe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Teardown undoes what tekit owns and, when the App asks for it, removes tekit itself.
 *
 * The dispatcher holds the exclusive gate during each call. The daemon stops the ensure engine
 * so it cannot write the removed settings back, executes the selected steps in [TeardownPlan]
 * order, and then settles the self registration.
 *
 * tekit's own row and install whitelist are removed only after every executed step succeeded and
 * only when the same run removes tekit itself. An installed App without its self row is silently
 * uninstalled by mdmservice, so a failed run re-asserts the row and whitelist.
 *
 * `teardown.execute` returns the settled result of self-removal under the same exclusive gate.
 * `teardown` acknowledges the scheduled self-removal for callers that use the deferred contract.
 */
internal class TeardownHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.Teardown) { params -> teardown(params, awaitSelfRemoval = false) }
        on(Methods.TeardownExecute) { params -> teardown(params, awaitSelfRemoval = true) }
    }

    private fun teardown(params: TeardownParams, awaitSelfRemoval: Boolean): TeardownResult {
        val plan = TeardownPlan.of(params.steps)
        val session = requireAttached()
        if (params.fromActionKey) {
            if (runtime.hydration.state != HydrationState.HYDRATED) {
                throw RpcException(ErrorCode.UNAVAILABLE, "Action Key teardown requires HYDRATED")
            }
            runtime.toast.show("正在卸载 tekit")
        }
        val report = TeardownReport()
        var finished = false
        try {
            // The ensure loop would re-add the settings that the SYSTEM step is about to remove.
            runtime.ensureEngine?.pause()
            for (step in plan.steps) {
                when (step) {
                    TeardownStep.UNINSTALL_APPS -> uninstallApps(params, report)
                    TeardownStep.MDM_ROWS -> deleteMdmRows(params, report)
                    TeardownStep.MDM_POLICY -> restoreMdmPolicy(params, report)
                    TeardownStep.SYSTEM -> restoreSystem(params, report)
                    TeardownStep.UNINSTALL_SELF -> Unit // Self removal depends on every prior step.
                }
            }
            finish(plan, report, session, awaitSelfRemoval)
            finished = true
        } finally {
            if (!finished) restartEnsure()
        }
        return TeardownResult(report.failures)
    }

    /**
     * Settles self removal after the other steps. A cleanup failure re-asserts registration
     * and restarts Ensure. Self removal runs only when selected and all earlier steps succeeded.
     */
    private fun finish(
        plan: TeardownPlan,
        report: TeardownReport,
        session: AppSession,
        awaitSelfRemoval: Boolean,
    ) {
        val removal = TeardownSelfRemoval.of(plan, report.succeeded)
        if (removal == null) {
            if (!report.succeeded) {
                reassertSelfRow(report)
                restartEnsure()
            }
            // A successful run without self removal keeps the engine stopped: restarting it would
            // write the settings that SYSTEM just restored back. The App drives any later run.
            return
        }
        val installer = runtime.installer
        if (installer == null) {
            report.record(
                TeardownStep.UNINSTALL_SELF,
                RpcException(ErrorCode.UNAVAILABLE, "the installer is not available").toError(),
            )
            reassertSelfRow(report)
            restartEnsure()
            return
        }
        val companionIds = CompanionProfile.ownedUserIds(runtime.system)
        if (companionIds == null) {
            report.record(
                TeardownStep.UNINSTALL_SELF,
                RpcException(
                    ErrorCode.UNAVAILABLE,
                    "cannot read Android profiles before teardown",
                ).toError(),
            )
            reassertSelfRow(report)
            restartEnsure()
            return
        }
        if (companionIds.size > 1) {
            report.record(
                TeardownStep.UNINSTALL_SELF,
                RpcException(
                    ErrorCode.BAD_REQUEST,
                    "more than one tekit Companion profile exists",
                ).toError(),
            )
            reassertSelfRow(report)
            restartEnsure()
            return
        }
        val companionUserId = companionIds.singleOrNull()
        if (companionUserId != null && !removeCompanionProfile(companionUserId, report)) {
            reassertSelfRow(report)
            restartEnsure()
            return
        }
        if (!removeSelfRow(removal, report)) {
            reassertSelfRow(report)
            restartEnsure()
            return
        }
        if (awaitSelfRemoval) {
            settleSelfRemoval(installer, session, report)
            runtime.scheduleShutdown()
            return
        }
        runtime.scope.launch {
            delay(SELF_UNINSTALL_DELAY_MS)
            selfUninstall(installer)
        }
        Log.i(TAG, "scheduled self-uninstall after the reply")
    }

    /** Removes the whole Companion profile before Main loses its own registration or APK. */
    private fun removeCompanionProfile(userId: Int, report: TeardownReport): Boolean {
        val manager = runtime.system.getSystemService(UserManager::class.java)
        if (manager == null) {
            report.record(
                TeardownStep.UNINSTALL_SELF,
                RpcException(ErrorCode.UNAVAILABLE, "the user manager is unavailable").toError(),
            )
            return false
        }
        return try {
            if (userIds(manager).none { it == userId }) return true
            val handleClass = Class.forName("android.os.UserHandle")
            val handle = handleClass.getConstructor(Int::class.javaPrimitiveType).newInstance(userId)
            val removed = UserManager::class.java
                .getMethod("removeUser", handleClass)
                .invoke(manager, handle) as? Boolean ?: false
            val absent = userIds(manager).none { it == userId }
            if (removed || absent) {
                Log.i(TAG, "removed tekit Companion profile user $userId")
                true
            } else {
                report.record(
                    TeardownStep.UNINSTALL_SELF,
                    RpcException(
                        ErrorCode.UNAVAILABLE,
                        "the Companion profile user $userId is still present",
                    ).toError(),
                )
                false
            }
        } catch (failure: Exception) {
            report.record(TeardownStep.UNINSTALL_SELF, "remove Companion profile user $userId", failure)
            false
        }
    }

    private fun userIds(manager: UserManager): List<Int> =
        manager.getUserProfiles().map { handle ->
            handle.javaClass.getMethod("getIdentifier").invoke(handle) as Int
        }

    /**
     * Removes the self row/whitelist the successful run selected. False when any part failed; the
     * caller then re-asserts both so tekit stays registered while it is still installed.
     */
    private fun removeSelfRow(removal: TeardownSelfRemoval, report: TeardownReport): Boolean {
        var removed = true
        // A device without mdmservice has no catalogue to update; a row/refresh failure is recorded
        // and checked at the end.
        val mdmInstalled = removal.row && mdmServiceInstalled(TeardownStep.MDM_ROWS, report)
        if (mdmInstalled) {
            removed = attemptStep(
                TeardownStep.MDM_ROWS,
                "delete the MDM row of ${Endpoints.APP_PACKAGE}",
                report,
            ) {
                runtime.mdmCatalog.delete(Endpoints.APP_PACKAGE)
            } && removed
        }
        if (removal.whitelist) {
            removed = attemptStep(
                TeardownStep.MDM_POLICY,
                "remove ${Endpoints.APP_PACKAGE} from the install whitelist",
                report,
            ) {
                runtime.settings.removeInstallWhitelist(listOf(Endpoints.APP_PACKAGE))
            } && removed
        }
        if (mdmInstalled) {
            removed = attemptStep(
                TeardownStep.MDM_ROWS,
                "refresh the MDM catalogue",
                report,
            ) {
                runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
            } && removed
        }
        // A failure recorded while checking the package service also keeps tekit.
        return removed && report.succeeded
    }

    /**
     * Puts tekit's self row back after a failure. mdmservice removes an installed package
     * whose row is missing, so the row and whitelist must exist before Ensure restarts and the run
     * returns. A failure here is recorded on the report; there is no state left to roll back.
     */
    private fun reassertSelfRow(report: TeardownReport) {
        attemptStep(TeardownStep.MDM_ROWS, "re-assert tekit's MDM row", report) {
            val row = runtime.selfRow
                ?: throw RpcException(ErrorCode.NOT_FOUND, "the self MDM row is not known yet")
            runtime.mdmCatalog.upsert(row)
        }
        attemptStep(TeardownStep.MDM_POLICY, "restore tekit's install whitelist entry", report) {
            runtime.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
        }
    }

    private fun settleSelfRemoval(installer: Installer, session: AppSession, report: TeardownReport) {
        val confirmed = try {
            installer.uninstall(Endpoints.APP_PACKAGE)
            true
        } catch (failure: Exception) {
            Log.w(TAG, "the self-uninstall reply did not confirm removal", failure)
            report.verifySelfRemoval(failure) {
                try {
                    Packages(session.packageManager).getPackageInfo(Endpoints.APP_PACKAGE)
                    false
                } catch (lookup: RpcException) {
                    if (lookup.code != ErrorCode.NOT_FOUND) throw lookup
                    true
                }
            }
        }
        if (confirmed) {
            Log.i(TAG, "confirmed that ${Endpoints.APP_PACKAGE} was removed")
        } else {
            reassertSelfRow(report)
        }
    }

    /**
     * Removes tekit itself, then exits even when the removal failed: the App may survive, but a
     * daemon whose App is being removed has nothing left to serve. A failed removal is logged and
     * re-asserts the self row before the exit, because the App is then still installed
     * without the row/whitelist this run already removed.
     */
    private fun selfUninstall(installer: Installer) {
        var removed = false
        try {
            installer.uninstall(Endpoints.APP_PACKAGE)
            removed = true
            Log.i(TAG, "uninstalled ${Endpoints.APP_PACKAGE}")
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) {
                removed = true
                Log.i(TAG, "${Endpoints.APP_PACKAGE} was already absent")
            } else {
                Log.e(TAG, "self-uninstall failed: ${failure.describe()}", failure)
            }
        } catch (failure: Exception) {
            Log.e(TAG, "self-uninstall failed: ${failure.describe()}", failure)
        }
        if (!removed) {
            reassertSelfRowQuietly()
        }
        runtime.shutdown()
    }

    /** Best-effort registration restore before an exit that follows a failed self-uninstall. */
    private fun reassertSelfRowQuietly() {
        try {
            val row = runtime.selfRow
                ?: throw RpcException(ErrorCode.NOT_FOUND, "the self MDM row is not known yet")
            runtime.mdmCatalog.upsert(row)
            runtime.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
            Log.i(TAG, "kept tekit registered because the self-uninstall failed")
        } catch (failure: Exception) {
            Log.e(
                TAG,
                "could not re-assert tekit's MDM row after the failed self-uninstall: " +
                    failure.describe(),
                failure,
            )
        }
    }

    /** Stops the run from touching a detached App's package services. */
    private fun requireAttached(): AppSession =
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")

    /** Uninstalls the managed Apps; a package that is already absent makes the step converge. */
    private fun uninstallApps(params: TeardownParams, report: TeardownReport) {
        val targets = TeardownPackages.uninstallable(params.managedApps)
        if (targets.isEmpty()) {
            return
        }
        val installer = runtime.installer
        if (installer == null) {
            report.record(
                TeardownStep.UNINSTALL_APPS,
                RpcException(ErrorCode.UNAVAILABLE, "the installer is not available").toError(),
            )
            return
        }
        for (packageName in targets) {
            // An absent package is reported as success by the installer, as plan §7.11 step 1 wants.
            attempt(TeardownStep.UNINSTALL_APPS, "uninstall $packageName", report) {
                installer.uninstall(packageName)
            }
        }
    }

    /**
     * Deletes the catalogue rows of the managed/MDM packages. tekit's own row is not touched here:
     * it is deferred to [finish], after every step succeeded.
     */
    private fun deleteMdmRows(params: TeardownParams, report: TeardownReport) {
        if (!mdmServiceInstalled(TeardownStep.MDM_ROWS, report)) {
            return
        }
        val targets = TeardownPackages.clean(params.managedApps + params.mdmPackages)
        for (packageName in targets) {
            attempt(TeardownStep.MDM_ROWS, "delete the MDM row of $packageName", report) {
                runtime.mdmCatalog.delete(packageName)
            }
        }
    }

    /**
     * Removes tekit's helper-policy rows, the managed packages' install whitelist entries and
     * refreshes MDM. tekit's own whitelist entry is deferred to [finish].
     */
    private fun restoreMdmPolicy(params: TeardownParams, report: TeardownReport) {
        val cleanup = MdmPolicyCleanup(runtime.settings, runtime.helperPolicy)
        val mdmInstalled = mdmServiceInstalled(TeardownStep.MDM_POLICY, report)
        if (mdmInstalled) {
            cleanup.removeHelperPolicies { device, failure ->
                report.record(
                    TeardownStep.MDM_POLICY,
                    "remove tekit's MDM policy $device",
                    failure,
                )
            }
        }
        val whitelist = TeardownPackages.clean(params.managedApps)
            .filter { it != Endpoints.APP_PACKAGE }
        if (whitelist.isNotEmpty()) {
            attempt(
                TeardownStep.MDM_POLICY,
                "remove the managed apps from the install whitelist",
                report,
            ) {
                cleanup.removeInstallWhitelist(whitelist)
            }
        }
        if (mdmInstalled) {
            attempt(TeardownStep.MDM_POLICY, "refresh the MDM catalogue", report) {
                runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
            }
        }
    }

    /**
     * Restores the system state tekit changed. Each setting is cleared only when its current value
     * is tekit's; an entry the user or the OEM wrote is left alone. The VPN state is undone by the
     * shared [VpnRestore], which reports every failed item on its own.
     */
    private fun restoreSystem(params: TeardownParams, report: TeardownReport) {
        val associations = SystemAssociationRestore(runtime.settings, runtime.packages)
        attempt(TeardownStep.SYSTEM, "remove tekit's accessibility service", report) {
            associations.removeAccessibility()
        }
        restoreVpn(report)
        attempt(TeardownStep.SYSTEM, "remove the VPN icon from the blacklist", report) {
            associations.removeVpnIcon()
        }
        attempt(TeardownStep.SYSTEM, "clear tekit's assistant", report) {
            associations.clearAssistant()
        }
        attempt(TeardownStep.SYSTEM, "restore ${EnsureTargets.DOCUMENTS_UI_PACKAGE}", report) {
            associations.restoreDocumentsUi()
        }
        val alwaysRun = runtime.ensureEngine?.currentPolicy()?.alwaysRunApps.orEmpty()
        val apps = TeardownPackages.clean(
            listOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE) + params.managedApps + alwaysRun,
        )
        attempt(TeardownStep.SYSTEM, "remove tekit's persistent-app entries", report) {
            associations.removePersistentApps(apps)
        }
        attempt(TeardownStep.SYSTEM, "revert the display density trial", report) {
            runtime.display.cancel()
        }
    }

    /** Restores the VPN settings the ensure pass wrote, recording each item that failed. */
    private fun restoreVpn(report: TeardownReport) {
        val failures = VpnRestore(
            settings = runtime.settings,
            appOps = runtime.appOps,
            packages = runtime.packages,
            appUid = runtime.session?.appUid,
        ).run()
        for (failure in failures) {
            report.record(TeardownStep.SYSTEM, failure.error)
        }
    }

    /** True when mdmservice is installed; a missing MDM is skipped, an unreadable state is recorded. */
    private fun mdmServiceInstalled(step: TeardownStep, report: TeardownReport): Boolean {
        val packages = runtime.packages
        if (packages == null) {
            report.record(
                step,
                RpcException(ErrorCode.UNAVAILABLE, "the package service is not available").toError(),
            )
            return false
        }
        return try {
            MdmPolicyCleanup.mdmServiceInstalled(packages)
        } catch (failure: RpcException) {
            report.record(step, "look up ${Endpoints.MDM_SERVICE_PACKAGE}", failure)
            false
        }
    }

    private inline fun <T> attempt(
        step: TeardownStep,
        what: String,
        report: TeardownReport,
        block: () -> T,
    ): T? = try {
        block()
    } catch (failure: Exception) {
        report.record(step, what, failure)
        Log.w(TAG, "$step: $what failed: ${failure.describe()}", failure)
        null
    }

    /** Runs [block] and records a failure; returns whether it succeeded. */
    private inline fun attemptStep(
        step: TeardownStep,
        what: String,
        report: TeardownReport,
        block: () -> Unit,
    ): Boolean = try {
        block()
        true
    } catch (failure: Exception) {
        report.record(step, what, failure)
        Log.w(TAG, "$step: $what failed: ${failure.describe()}", failure)
        false
    }

    private fun restartEnsure() {
        val engine = runtime.ensureEngine ?: return
        engine.restart(runtime.scope)
        Log.i(TAG, "teardown did not complete; the ensure engine is protecting the device again")
    }

    private companion object {
        const val TAG = "tekit-daemon-teardown"
        const val SELF_UNINSTALL_DELAY_MS = 1_000L

    }
}
