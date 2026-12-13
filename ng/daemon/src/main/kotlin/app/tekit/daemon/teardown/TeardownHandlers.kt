package app.tekit.daemon.teardown

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.mdm.SelfRegistration
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.ListCodec
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.describe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * `teardown`: undoes what tekit owns and, when the App asks for it, removes tekit itself.
 *
 * The call runs under the dispatcher's exclusive gate (`teardown` is a mutating method): no other
 * write starts while it runs. The daemon stops the ensure engine so it cannot write the removed
 * settings back, executes the selected steps in [TeardownPlan] order, and then settles the self
 * registration.
 *
 * tekit's own row and install whitelist are removed only after every executed step succeeded and
 * only when the same run removes tekit itself. An installed App without its self row is silently
 * uninstalled by mdmservice, so a failed run re-asserts the row and whitelist and restarts the
 * ensure engine; it never leaves an installed tekit unregistered.
 *
 * `UNINSTALL_SELF` is never part of the reply path. Only a run without failures schedules it; the
 * scheduling happens before the reply but the uninstall happens about a second later, so the frame
 * leaves the daemon first. A failed run keeps tekit installed, restarts the ensure engine and
 * returns the failures for the App to show and retry.
 */
internal class TeardownHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.Teardown) { params -> teardown(params) }
    }

    private fun teardown(params: TeardownParams): TeardownResult {
        val plan = TeardownPlan.of(params.steps)
        val session = requireAttached()
        // The ensure loop would re-add the settings that the SYSTEM step is about to remove.
        runtime.ensureEngine?.stop()
        val report = TeardownReport()
        for (step in plan.steps) {
            when (step) {
                TeardownStep.UNINSTALL_APPS -> uninstallApps(params, report)
                TeardownStep.MDM_ROWS -> deleteMdmRows(params, report)
                TeardownStep.MDM_POLICY -> restoreMdmPolicy(params, report)
                TeardownStep.SYSTEM -> restoreSystem(params, report, session)
                // Self removal is deferred until after the reply; finish() decides whether.
                TeardownStep.UNINSTALL_SELF -> Unit
            }
        }
        finish(plan, report, session)
        return TeardownResult(report.failures)
    }

    /**
     * Settles self removal after the steps ran: on a failure it re-asserts the self registration and
     * restarts Ensure; on success it removes the selected self row/whitelist and schedules the
     * uninstall. The row and whitelist are removed only here, after everything else succeeded.
     */
    private fun finish(plan: TeardownPlan, report: TeardownReport, session: AppSession) {
        val removal = TeardownSelfRemoval.of(plan, report.succeeded)
        if (removal == null) {
            if (!report.succeeded) {
                reassertSelfRegistration(session, report)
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
            reassertSelfRegistration(session, report)
            restartEnsure()
            return
        }
        if (!removeSelfRegistration(removal, report)) {
            reassertSelfRegistration(session, report)
            restartEnsure()
            return
        }
        runtime.scope.launch {
            delay(SELF_UNINSTALL_DELAY_MS)
            selfUninstall(installer, session)
        }
        Log.i(TAG, "scheduled self-uninstall after the reply")
    }

    /**
     * Removes the self row/whitelist the successful run selected. False when any part failed; the
     * caller then re-asserts both so tekit stays registered while it is still installed.
     */
    private fun removeSelfRegistration(removal: TeardownSelfRemoval, report: TeardownReport): Boolean {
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
     * Puts tekit's self registration back after a failure. mdmservice removes an installed package
     * whose row is missing, so the row and whitelist must exist before Ensure restarts and the run
     * returns. A failure here is recorded on the report; there is no state left to roll back.
     */
    private fun reassertSelfRegistration(session: AppSession, report: TeardownReport) {
        attemptStep(TeardownStep.MDM_ROWS, "re-assert tekit's MDM row", report) {
            SelfRegistration.assert(session, runtime.mdmCatalog)
        }
        attemptStep(TeardownStep.MDM_POLICY, "restore tekit's install whitelist entry", report) {
            runtime.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
        }
    }

    /**
     * Removes tekit itself, then exits even when the removal failed: the App may survive, but a
     * daemon whose App is being removed has nothing left to serve. A failed removal is logged and
     * re-asserts the self registration before the exit, because the App is then still installed
     * without the row/whitelist this run already removed.
     */
    private fun selfUninstall(installer: Installer, session: AppSession) {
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
            reassertSelfRegistrationQuietly(session)
        }
        runtime.shutdown()
    }

    /** Best-effort registration restore before an exit that follows a failed self-uninstall. */
    private fun reassertSelfRegistrationQuietly(session: AppSession) {
        try {
            SelfRegistration.assert(session, runtime.mdmCatalog)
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
        val mdmInstalled = mdmServiceInstalled(TeardownStep.MDM_POLICY, report)
        if (mdmInstalled) {
            for (device in MDM_POLICY_ROWS) {
                attempt(TeardownStep.MDM_POLICY, "remove tekit's MDM policy $device", report) {
                    runtime.helperPolicy.remove(device)
                }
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
                runtime.settings.removeInstallWhitelist(whitelist)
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
     * is tekit's; an entry the user or the OEM wrote is left alone.
     */
    private fun restoreSystem(params: TeardownParams, report: TeardownReport, session: AppSession) {
        removeAccessibility(report)
        clearAlwaysOnVpn(report)
        removeVpnIcon(report)
        clearAssistant(report)
        restoreDocumentsUi(report)
        restoreVpnConfirmDialog(report)
        removePersistentApps(params, report)
        restoreVpnAppOp(session.appUid, report)
        attempt(TeardownStep.SYSTEM, "revert the display density trial", report) {
            runtime.display.cancel()
        }
    }

    private fun removeAccessibility(report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "remove tekit's accessibility service", report) {
            val remaining = runtime.settings
                .removeAccessibilityComponent(Endpoints.ACCESSIBILITY_COMPONENT)
            val services = remaining
                ?: runtime.settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES)
            if (ListCodec.values(services, ':').isEmpty() &&
                runtime.settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED) != "0"
            ) {
                runtime.settings.putSecure(EnsureTargets.ACCESSIBILITY_ENABLED, "0")
            }
        }
    }

    private fun clearAlwaysOnVpn(report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "clear tekit's always-on VPN", report) {
            if (runtime.settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) != Endpoints.APP_PACKAGE) {
                return@attempt
            }
            // Lockdown first: if the package write fails, a retry still sees tekit as the VPN app.
            if (runtime.settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN) == "1") {
                runtime.settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN, null)
            }
            runtime.settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_APP, null)
        }
    }

    private fun removeVpnIcon(report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "remove the VPN icon from the blacklist", report) {
            runtime.settings.removeIconBlacklist(EnsureTargets.VPN_ICON)
        }
    }

    private fun clearAssistant(report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "clear tekit's assistant", report) {
            if (isTekitAssistant(runtime.settings.secure(EnsureTargets.ASSISTANT))) {
                runtime.settings.putSecure(EnsureTargets.ASSISTANT, null)
            }
        }
    }

    private fun isTekitAssistant(value: String?): Boolean {
        val component = value?.let(ComponentName::unflattenFromString) ?: return false
        return component == ASSISTANT_TARGET
    }

    private fun restoreDocumentsUi(report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "restore ${EnsureTargets.DOCUMENTS_UI_PACKAGE}", report) {
            val packages = runtime.packages
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
            try {
                if (packages.getApplicationEnabledSetting(EnsureTargets.DOCUMENTS_UI_PACKAGE) !=
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                ) {
                    packages.setApplicationEnabledSetting(
                        EnsureTargets.DOCUMENTS_UI_PACKAGE,
                        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                        0,
                    )
                }
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) {
                    throw failure
                }
            } catch (failure: IllegalArgumentException) {
                // The package is not installed; there is no enabled state to restore.
            }
        }
    }

    private fun restoreVpnConfirmDialog(report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "restore the VPN confirmation dialog", report) {
            val packages = runtime.packages
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
            try {
                if (packages.getComponentEnabledSetting(EnsureTargets.VPN_CONFIRM_DIALOG) !=
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                ) {
                    packages.setComponentEnabledSetting(
                        EnsureTargets.VPN_CONFIRM_DIALOG,
                        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                        0,
                    )
                }
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) {
                    throw failure
                }
            } catch (failure: IllegalArgumentException) {
                // The package is not installed; there is no component state to restore.
            }
        }
    }

    private fun removePersistentApps(params: TeardownParams, report: TeardownReport) {
        val alwaysRun = runtime.ensureEngine?.currentPolicy()?.alwaysRunApps.orEmpty()
        val apps = TeardownPackages.clean(
            listOf(Endpoints.APP_PACKAGE) + params.managedApps + alwaysRun,
        )
        attempt(TeardownStep.SYSTEM, "remove tekit's persistent-app entries", report) {
            runtime.settings.removePersistentApps(apps)
        }
    }

    private fun restoreVpnAppOp(appUid: Int, report: TeardownReport) {
        attempt(TeardownStep.SYSTEM, "restore the App's activate_vpn app op", report) {
            runtime.appOps.setMode(
                AppOps.ACTIVATE_VPN,
                appUid,
                Endpoints.APP_PACKAGE,
                AppOpsManager.MODE_DEFAULT,
            )
        }
        if (!mdmServiceInstalled(TeardownStep.SYSTEM, report)) {
            return
        }
        attempt(TeardownStep.SYSTEM, "restore the MDM activate_vpn app op", report) {
            val packages = runtime.packages
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
            runtime.appOps.setMode(
                AppOps.ACTIVATE_VPN,
                packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE),
                Endpoints.MDM_SERVICE_PACKAGE,
                AppOpsManager.MODE_DEFAULT,
            )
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
            packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
            true
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) {
                Log.i(TAG, "${Endpoints.MDM_SERVICE_PACKAGE} is not installed; skipping its state")
                false
            } else {
                report.record(step, "look up ${Endpoints.MDM_SERVICE_PACKAGE}", failure)
                false
            }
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

        val MDM_POLICY_ROWS = listOf(
            HelperPolicyStore.USB_ADB_DEVICE,
            HelperPolicyStore.BLUETOOTH_DEVICE,
        )

        val ASSISTANT_TARGET: ComponentName =
            ComponentName.unflattenFromString(EnsureTargets.ASSISTANT_COMPONENT)
                ?: throw IllegalStateException("the ensure assistant component is malformed")
    }
}
