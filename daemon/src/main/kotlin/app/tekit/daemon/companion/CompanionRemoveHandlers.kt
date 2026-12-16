package app.tekit.daemon.companion

import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.ensure.EnsureEngine
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.mdm.SelfRegistration
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.ListCodec
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.VpnRestore
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.VpnRestoreFailure
import app.tekit.protocol.VpnRestoreStep
import app.tekit.protocol.describe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private typealias MainCompanionRemoveScope =
    CompanionRemoveScope<SettingsStore, Packages, Installer, DisplayDensity, EnsureEngine>

/**
 * `companion.remove`: removes the main-user App and everything tekit registered or changed for the
 * main user.
 *
 * The run always uses the main-user settings, package service, installer, display and ensure
 * engine, whatever user the daemon targets. The target-user services are not read or written. When
 * the main App is not attached, the main package service and installer supplied by the primary
 * session still carry the cleanup and the removal.
 *
 * The call holds the dispatcher's exclusive gate. The handler stops the main-user ensure engine so
 * it cannot write the restored settings back, restores the main-user settings and tekit's
 * helper-policy rows, and removes app.tekit's own MDM row and install-whitelist entry. The
 * main-user App is removed after the reply, so the frame leaves the daemon first; the call is
 * idempotent when the App is already absent.
 *
 * A failed run before the reply does not remove the main App: it re-asserts tekit's main-user
 * registration when the main App session is attached, restarts the main-user ensure engine, and
 * returns the failures in the result. A removal that fails after the reply is logged and recorded
 * while the daemon stays serving; a daemon targeting the main user exits after the removal attempt.
 */
internal class CompanionRemoveHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.CompanionRemove) { remove() }
    }

    private fun remove(): CompanionRemoveResult {
        val caller = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val scope = selectCompanionRemoveScope(
            targetUserId = runtime.targetUserId,
            targetAppUid = caller.appUid,
            companionAppUid = runtime.companionSession?.appUid,
            mainSettings = runtime.mainSettings,
            mainPackages = runtime.mainPackages,
            mainInstaller = runtime.mainInstaller,
            mainDisplay = runtime.mainDisplay,
            targetEnsureEngine = runtime.ensureEngine,
            mainEnsureEngine = runtime.mainEnsureEngine,
            mainAppUid = { packages -> packages.getPackageUid(Endpoints.APP_PACKAGE) },
        )
        val mainSession = mainAppSession()
        scope.ensureEngine?.stop()
        val report = CompanionRemoveReport()
        val mdmInstalled = mdmServiceInstalled(scope, report)
        restoreSystem(scope, report)
        restoreHelperPolicy(mdmInstalled, report)
        if (report.succeeded) {
            removeSelfRegistration(scope, mdmInstalled, report)
        } else {
            recoverAfterFailure(scope, mainSession, report)
            return report.result()
        }
        if (!report.succeeded) {
            recoverAfterFailure(scope, mainSession, report)
            return report.result()
        }
        val installer = scope.installer
        if (installer == null) {
            report.record(
                "uninstall ${Endpoints.APP_PACKAGE}",
                RpcException(ErrorCode.UNAVAILABLE, "the main installer is not available"),
            )
            recoverAfterFailure(scope, mainSession, report)
            return report.result()
        }
        scheduleMainAppRemoval(installer, mainSession)
        return report.result()
    }

    /**
     * The attached main-user App session: the primary session on a main-target daemon, the
     * companion session on a daemon targeting another user. Null when no main-user App is attached.
     */
    private fun mainAppSession(): AppSession? =
        if (runtime.targetUserId == Endpoints.USER_ID) runtime.session else runtime.companionSession

    /** Resolves the main package service and removes tekit's main-user settings that tekit set. */
    private fun restoreSystem(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        removeAccessibility(scope, report)
        restoreVpn(scope, report)
        removeVpnIcon(scope, report)
        clearAssistant(scope, report)
        restoreDocumentsUi(scope, report)
        removePersistentApps(scope, report)
        attempt(report, "revert the main-user display density trial") {
            scope.display.cancel()
        }
    }

    private fun removeAccessibility(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        val settings = scope.settings
        attempt(report, "remove tekit's accessibility service from the main user") {
            val remaining = settings.removeAccessibilityComponent(Endpoints.ACCESSIBILITY_COMPONENT)
            val services = remaining
                ?: settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES)
            if (ListCodec.values(services, ':').isEmpty() &&
                settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED) != "0"
            ) {
                settings.putSecure(EnsureTargets.ACCESSIBILITY_ENABLED, "0")
            }
        }
    }

    /** Restores the main-user VPN settings and records each item that failed. */
    private fun restoreVpn(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        val mainAppAbsent = scope.packages != null && scope.appUid == null
        val failures = VpnRestore(
            settings = scope.settings,
            appOps = runtime.appOps,
            packages = scope.packages,
            appUid = scope.appUid,
        ).run()
        for (failure in failures) {
            if (mainAppAbsent && isMissingMainAppOpFailure(failure)) {
                Log.i(TAG, "the main App is absent; its activate_vpn app op needs no restore")
                continue
            }
            report.record(failure.error)
        }
    }

    /**
     * An app op restore failure for a main App that is not installed. The app op belongs to the
     * removed package, while the mdmservice app op and the VPN settings were still restored.
     */
    private fun isMissingMainAppOpFailure(failure: VpnRestoreFailure): Boolean =
        failure.step == VpnRestoreStep.APP_OPS &&
            failure.error.message?.startsWith("restore the App's activate_vpn app op:") == true

    private fun removeVpnIcon(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        attempt(report, "remove the VPN icon from the main user's blacklist") {
            scope.settings.removeIconBlacklist(EnsureTargets.VPN_ICON)
        }
    }

    private fun clearAssistant(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        attempt(report, "clear tekit's main-user assistant") {
            if (isTekitAssistant(scope.settings.secure(EnsureTargets.ASSISTANT))) {
                scope.settings.putSecure(EnsureTargets.ASSISTANT, null)
            }
        }
    }

    private fun isTekitAssistant(value: String?): Boolean {
        val component = value?.let(ComponentName::unflattenFromString) ?: return false
        return component == ASSISTANT_TARGET
    }

    private fun restoreDocumentsUi(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        attempt(report, "restore ${EnsureTargets.DOCUMENTS_UI_PACKAGE} for the main user") {
            val packages = scope.packages
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the main package service is not available")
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

    private fun removePersistentApps(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        val alwaysRun = scope.ensureEngine?.currentPolicy()?.alwaysRunApps.orEmpty()
        val apps = CompanionRemoveTargets.persistentApps(alwaysRun)
        attempt(report, "remove tekit's main-user persistent-app entries") {
            scope.settings.removePersistentApps(apps)
        }
    }

    /**
     * Removes tekit's helper-policy rows and refreshes MDM. A missing mdmservice is skipped, so a
     * device without it converges without touching the provider.
     */
    private fun restoreHelperPolicy(mdmInstalled: Boolean, report: CompanionRemoveReport) {
        if (!mdmInstalled) {
            return
        }
        for (device in CompanionRemoveTargets.helperPolicyDevices) {
            attempt(report, "remove tekit's MDM policy $device") {
                runtime.helperPolicy.remove(device)
            }
        }
        attempt(report, "refresh the MDM catalogue") {
            runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        }
    }

    /**
     * Removes app.tekit's main-user install-whitelist entry and MDM row. The whitelist is removed
     * first, so a failed row delete leaves the row in place while the whitelist can be restored
     * without an App session.
     */
    private fun removeSelfRegistration(
        scope: MainCompanionRemoveScope,
        mdmInstalled: Boolean,
        report: CompanionRemoveReport,
    ) {
        if (!mdmInstalled) {
            return
        }
        if (!attemptStep(report, "remove ${Endpoints.APP_PACKAGE} from the main-user install whitelist") {
                scope.settings.removeInstallWhitelist(CompanionRemoveTargets.selfPackages)
            }
        ) {
            return
        }
        if (!attemptStep(report, "delete the MDM row of ${Endpoints.APP_PACKAGE}") {
                runtime.mdmCatalog.delete(Endpoints.APP_PACKAGE)
            }
        ) {
            return
        }
        attemptStep(report, "refresh the MDM catalogue") {
            runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        }
    }

    /** True when mdmservice is installed; a missing MDM is skipped, an unreadable state is recorded. */
    private fun mdmServiceInstalled(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ): Boolean {
        val packages = scope.packages
        if (packages == null) {
            report.record(
                "look up ${Endpoints.MDM_SERVICE_PACKAGE}",
                RpcException(ErrorCode.UNAVAILABLE, "the main package service is not available"),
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
                report.record("look up ${Endpoints.MDM_SERVICE_PACKAGE}", failure)
                false
            }
        }
    }

    /**
     * Puts tekit's main-user registration back after a failed run and restarts the main-user
     * ensure engine. The row needs the attached main App session; when no main App is attached,
     * the failure is logged without guessing its build metadata.
     */
    private fun recoverAfterFailure(
        scope: MainCompanionRemoveScope,
        mainSession: AppSession?,
        report: CompanionRemoveReport,
    ) {
        if (mainSession != null) {
            attemptStep(report, "re-assert tekit's main-user MDM row") {
                SelfRegistration.assert(mainSession, runtime.mdmCatalog)
            }
            attemptStep(report, "restore tekit's main-user install whitelist entry") {
                scope.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
            }
        } else {
            Log.w(
                TAG,
                "the main App is not attached; tekit's main-user MDM registration cannot be re-asserted",
            )
        }
        scope.ensureEngine?.restart(runtime.scope)
        Log.i(TAG, "companion.remove did not complete; the main ensure engine is protecting the main user again")
    }

    /**
     * Schedules the main App removal after the reply. The main App's row and whitelist are already
     * gone; a failed removal logs the reason, records it in `system.status`, and re-asserts the
     * registration when the main App session is still attached.
     */
    private fun scheduleMainAppRemoval(installer: Installer, mainSession: AppSession?) {
        runtime.scope.launch {
            delay(APP_REMOVE_DELAY_MS)
            removeMainApp(installer, mainSession)
        }
        Log.i(TAG, "scheduled the main-user ${Endpoints.APP_PACKAGE} removal after the reply")
    }

    private fun removeMainApp(installer: Installer, mainSession: AppSession?) {
        var removed = false
        try {
            installer.uninstall(Endpoints.APP_PACKAGE)
            removed = true
            Log.i(TAG, "removed the main-user ${Endpoints.APP_PACKAGE}")
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) {
                removed = true
                Log.i(TAG, "the main-user ${Endpoints.APP_PACKAGE} was already absent")
            } else {
                Log.e(TAG, "main-user App removal failed: ${failure.describe()}", failure)
            }
        } catch (failure: Exception) {
            Log.e(TAG, "main-user App removal failed: ${failure.describe()}", failure)
        }
        if (!removed) {
            runtime.recordError("companion.remove could not remove the main-user ${Endpoints.APP_PACKAGE}")
            reassertRegistrationQuietly(mainSession)
        }
        if (runtime.targetUserId == Endpoints.USER_ID) {
            runtime.shutdown()
        }
    }

    /** Best-effort registration restore after a failed main App removal. */
    private fun reassertRegistrationQuietly(mainSession: AppSession?) {
        if (mainSession == null) {
            Log.w(
                TAG,
                "the main App is not attached; the failed main-user App removal leaves its registration unchanged",
            )
            return
        }
        try {
            SelfRegistration.assert(mainSession, runtime.mdmCatalog)
            runtime.mainSettings.addInstallWhitelist(Endpoints.APP_PACKAGE)
            Log.i(TAG, "kept the main-user tekit registered because its removal failed")
        } catch (failure: Exception) {
            Log.e(
                TAG,
                "could not re-assert tekit's main-user MDM row after the failed removal: " +
                    failure.describe(),
                failure,
            )
        }
    }

    private inline fun <T> attempt(
        report: CompanionRemoveReport,
        what: String,
        block: () -> T,
    ): T? = try {
        block()
    } catch (failure: Exception) {
        report.record(what, failure)
        Log.w(TAG, "$what failed: ${failure.describe()}", failure)
        null
    }

    /** Runs [block] and records a failure; returns whether it succeeded. */
    private inline fun attemptStep(
        report: CompanionRemoveReport,
        what: String,
        block: () -> Unit,
    ): Boolean = try {
        block()
        true
    } catch (failure: Exception) {
        report.record(what, failure)
        Log.w(TAG, "$what failed: ${failure.describe()}", failure)
        false
    }

    private companion object {
        const val TAG = "tekit-daemon-companion-remove"
        const val APP_REMOVE_DELAY_MS = 1_000L

        val ASSISTANT_TARGET: ComponentName =
            ComponentName.unflattenFromString(EnsureTargets.ASSISTANT_COMPONENT)
                ?: throw IllegalStateException("the ensure assistant component is malformed")
    }
}
