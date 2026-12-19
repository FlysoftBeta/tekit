package app.tekit.daemon.companion

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.daemon.MainScope
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.ensure.clearAutoActivationMirror
import app.tekit.daemon.system.ListCodec
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.requireVpnProviderRemovable
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

private typealias MainCompanionRemoveScope = MainScope

private data class MainCompanionRegistration(val row: MdmRow?, val whitelisted: Boolean)

/** Removes the main-user Companion, confirms its absence and handles recovery under one exclusive RPC. */
internal class CompanionRemoveHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.CompanionRemove) { remove() }
    }

    private fun remove(): CompanionRemoveResult {
        if (!DaemonTarget.isValid(runtime.targetUserId)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "companion.remove requires a managed daemon target",
            )
        }
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val scope = runtime.mainScope
        val report = CompanionRemoveReport()
        if (!attemptStep(report, "check whether the main Companion can be removed") {
                scope.settings.requireVpnProviderRemovable(Endpoints.APP_PACKAGE)
            }
        ) {
            return report.result()
        }
        val installer = scope.installer
        val packages = scope.packages
        if (installer == null || packages == null) {
            report.record(
                "prepare to uninstall ${Endpoints.APP_PACKAGE}",
                RpcException(ErrorCode.UNAVAILABLE, "the main package service or installer is not available"),
            )
            return report.result()
        }
        scope.ensureEngine?.stop()
        val mdmInstalled = mdmServiceInstalled(scope, report)
        restoreSystem(scope, report)
        restoreHelperPolicy(mdmInstalled, report)
        val registration = if (report.succeeded && mdmInstalled) {
            removeSelfRegistration(scope, report)
        } else {
            null
        }
        if (report.succeeded) {
            attempt(report, "uninstall ${Endpoints.APP_PACKAGE} from the main user") {
                scope.settings.requireVpnProviderRemovable(Endpoints.APP_PACKAGE)
                uninstallMainCompanion(
                    uninstall = { installer.uninstall(Endpoints.APP_PACKAGE) },
                    isInstalled = { packages.isInstalledForUser(Endpoints.APP_PACKAGE) },
                    waitForRemoval = { SystemClock.sleep(COMPANION_REMOVE_CONFIRM_INTERVAL_MS) },
                )
            }
        }
        if (!report.succeeded) {
            recoverAfterFailure(scope, packages, registration, report)
        }
        return report.result()
    }

    /** Resolves the main package service and removes tekit's main-user settings that tekit set. */
    private fun restoreSystem(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        removeAccessibility(scope, report)
        clearAssistant(scope, report)
        clearAutoActivation(scope, report)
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

    private fun clearAutoActivation(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ) {
        attempt(report, "clear the main-user auto activation setting") {
            clearAutoActivationMirror(
                read = { scope.settings.global(Endpoints.AUTO_ACTIVATION_ENABLED_KEY) },
                write = { value ->
                    scope.settings.putGlobal(Endpoints.AUTO_ACTIVATION_ENABLED_KEY, value)
                },
            )
        }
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

    /** Captures tekit's own row and whitelist entry, then clears them and refreshes the catalogue. */
    private fun removeSelfRegistration(
        scope: MainCompanionRemoveScope,
        report: CompanionRemoveReport,
    ): MainCompanionRegistration? {
        val registration = attempt(report, "read tekit's main-user registration") {
            MainCompanionRegistration(
                row = runtime.mdmCatalog.queryByPackage(Endpoints.APP_PACKAGE),
                whitelisted = scope.settings.hasInstallWhitelistEntry(Endpoints.APP_PACKAGE),
            )
        } ?: return null
        if (!attemptStep(report, "remove ${Endpoints.APP_PACKAGE} from the main-user install whitelist") {
                scope.settings.removeInstallWhitelist(CompanionRemoveTargets.selfPackages)
            }
        ) {
            return registration
        }
        if (!attemptStep(report, "delete the MDM row of ${Endpoints.APP_PACKAGE}") {
                runtime.mdmCatalog.delete(Endpoints.APP_PACKAGE)
            }
        ) {
            return registration
        }
        attemptStep(report, "refresh the MDM catalogue") {
            runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        }
        return registration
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

    /** Restores captured registration for a possibly installed Companion and revives Ensure. */
    private fun recoverAfterFailure(
        scope: MainCompanionRemoveScope,
        packages: Packages,
        registration: MainCompanionRegistration?,
        report: CompanionRemoveReport,
    ) {
        if (registration != null && attempt(report, "check the main Companion during recovery") {
                packages.isInstalledForUser(Endpoints.APP_PACKAGE)
            } != false
        ) {
            if (registration.whitelisted) {
                attemptStep(report, "restore tekit's main-user install whitelist entry") {
                    scope.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
                }
            }
            registration.row?.let { row ->
                attemptStep(report, "restore tekit's main-user MDM row") {
                    runtime.mdmCatalog.upsert(row)
                    runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
                }
            }
        }
        attempt(report, "restart the main-user ensure engine") {
            scope.restartEnsure(runtime.scope)
        }
        runtime.recordError(report.failures.joinToString("; ") { it.error.message })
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

        val ASSISTANT_TARGET: ComponentName =
            ComponentName.unflattenFromString(EnsureTargets.ASSISTANT_COMPONENT)
                ?: throw IllegalStateException("the ensure assistant component is malformed")
    }
}
